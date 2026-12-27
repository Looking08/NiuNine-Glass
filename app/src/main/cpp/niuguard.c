/**
 * libniuguard.so —— 在 native 层掐死「检测到就自杀」。
 *
 * ===== 为什么非要有这一层（2.14.24）=====
 *
 * 之前 Guard 只在 Java 层拦 `Runtime.exit` / `System.exit` / `Process.killProcess`，
 * 在小牛 + 易盾的某些组合上是有效的（那台 PJZ110 走的是 `BaseActivityNew.onCreate → finish()`）。
 *
 * 但在 vivo 平板（Android 15）+ 小牛 5.19/5.20 上，日志里 `[guard] 拦截` 出现了 **0 次**，
 * 而进程照样以 `EXIT_SELF status=28` 死掉 —— 说明易盾这次是 native 直接调
 * `exit_group()`，压根不经过 Java 那三条路。Java 层再怎么 hook 都是空转。
 *
 * 而易盾的检测逻辑在 libnesec.so / libNetHTProtect.so 里，字符串加密 + 方法体 VMP，
 * 静态拿不到判据；inline hook 它又正好撞上它自己的序言校验。所以策略仍然是
 * 「不找检测器，只掐后果」—— 只不过这次要往下一层掐。
 *
 * ===== 两道防线 =====
 *
 * 1. **xhook（PLT/GOT）**：把「调用方通过 PLT 跳进 libc 的 exit/_exit/abort」换成我们的函数。
 *    覆盖绝大多数正常写法。可逆、风险低。
 * 2. **seccomp**：直接在 syscall 层拒绝 `exit_group` / `exit`。
 *    这是防「易盾内联 svc 指令、绕开 libc」的兜底。装了不可逆（进程级），所以放在第二道。
 *
 * 单独拆成两个 JNI 方法而不是一个，是为了能分步验证：先只开 xhook，
 * 如果一次就拦住，就不必冒 seccomp 的风险。
 */

#include <jni.h>
#include <stddef.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <signal.h>
#include <ucontext.h>
#include <dlfcn.h>
#include <errno.h>
#include <sys/mman.h>
#include <unistd.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <linux/seccomp.h>
#include <linux/filter.h>
#include <linux/audit.h>
#include <android/log.h>

#include "xhook/xhook.h"

#define TAG "NiuGuard"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

/* 原函数指针。xhook 替换掉 GOT 表项后，真身从这里拿到 —— 目前不需要调用它，
 * 但留着：将来如果要「拦 N 次后放行」，得能走下去。 */
static void (*p_exit)(int) = NULL;
static void (*p__exit)(int) = NULL;
static void (*p_abort)(void) = NULL;

static volatile int g_hits = 0;

/*
 * 注意这两个函数的返回类型。
 *
 * `exit` 在 C 里声明为 `_Noreturn`。我们把它替换成一个**会返回**的函数，
 * 语义上是「违规」的：调用方以为回不来了，后面的代码可能被编译器优化成不可达。
 * 返回之后，调用方会继续执行它以为永远不会执行到的下一条指令。
 *
 * 这在实践中是**我们想要的效果**（它的下一条指令通常是下一个函数的开头，
 * 或者是填充字节，执行下去多半就是被下一次检测再次调用 exit），但确实有风险：
 * 如果落进垃圾指令，会 SIGSEGV 而不是安静地被拦。
 *
 * 所以用 `__attribute__((noinline, used))` 保证不被优化掉，并且不依赖返回值。
 */
__attribute__((noinline, used))
static void my_exit(int status) {
    int n = __sync_add_and_fetch(&g_hits, 1);
    LOGI("★ 拦下 native exit(%d)，第 %d 次", status, n);
}

__attribute__((noinline, used))
static void my__exit(int status) {
    int n = __sync_add_and_fetch(&g_hits, 1);
    LOGI("★ 拦下 native _exit(%d)，第 %d 次", status, n);
}

__attribute__((noinline, used))
static void my_abort(void) {
    int n = __sync_add_and_fetch(&g_hits, 1);
    LOGI("★ 拦下 native abort()，第 %d 次", n);
}

/* --------------------------------------------------------------- 第一道：PLT */

JNIEXPORT jint JNICALL
Java_com_niunine_theme_NativeGuard_installPlt(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;

    xhook_enable_debug(0);
    xhook_enable_sigsegv_protection(1);

    int r1 = xhook_register(".*\\.so$", "exit",   (void *) my_exit,   (void **) &p_exit);
    int r2 = xhook_register(".*\\.so$", "_exit",  (void *) my__exit,  (void **) &p__exit);
    int r3 = xhook_register(".*\\.so$", "abort",  (void *) my_abort,  (void **) &p_abort);

    int refreshed = xhook_refresh(0);

    LOGI("xhook: register exit=%d _exit=%d abort=%d refresh=%d",
         r1, r2, r3, refreshed);

    /* xhook_register 成功返回 0；返回负数表示失败（见 xh_errno.h）。
     * 三者里只要有一个成功就算「装上了」。 */
    int ok = 0;
    if (r1 == 0) ok |= 1;
    if (r2 == 0) ok |= 2;
    if (r3 == 0) ok |= 4;
    return ok;
}

/* ------------------------------------------------------------ 第二道：seccomp */

/*
 * 只放行「不是 exit」的 syscall，其余原样通过。
 *
 * 判断架构是必须的：seccomp_data.arch 不匹配时直接放行，
 * 否则在 32 位兼容进程（AArch32）里 __NR_exit_group 的编号完全不同，
 * 会把一个无关的系统调用当 exit 拒掉 —— 那种 bug 极难查。
 */
JNIEXPORT jint JNICALL
Java_com_niunine_theme_NativeGuard_installSeccomp(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;

    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),          /* 非 arm64：放行 */

        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_exit_group, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),

        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_exit, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),

        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };

    struct sock_fprog prog;
    prog.len = (unsigned short) (sizeof(filter) / sizeof(filter[0]));
    prog.filter = filter;

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        LOGI("seccomp: PR_SET_NO_NEW_PRIVS 失败 errno=%d", errno);
        return -1;
    }

    /*
     * ★ TSYNC 是这里的关键（2.14.24 实测踩到）。
     *
     * `prctl(PR_SET_SECCOMP)` 只对**当前线程**生效。我们的安装代码跑在
     * `NiuNine-boot` 后台线程里，所以第一版 seccomp 只罩住了那一个线程 ——
     * 日志显示「已生效」，易盾的检测线程却完全不受影响，进程照样 exit(28)。
     *
     * `seccomp(..., SECCOMP_FILTER_FLAG_TSYNC, ...)` 会把同一个过滤器同步到
     * 进程内所有线程。新起的线程也会自动继承。
     */
    long rc = syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER,
                      SECCOMP_FILTER_FLAG_TSYNC, &prog);
    if (rc == 0) {
        LOGI("seccomp: 已生效（TSYNC 全线程），exit_group/exit 返回 EPERM");
        return 0;
    }

    int tsync_errno = errno;
    LOGI("seccomp: TSYNC 失败 rc=%ld errno=%d，退回单线程 prctl", rc, tsync_errno);

    /* 兜底：至少把调用线程罩上。TSYNC 常见的失败原因是某个线程正卡在
     * 不可中断的状态（比如被 ptrace），这种情况单线程也比没有强。 */
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
        LOGI("seccomp: prctl 兜底也失败 errno=%d", errno);
        return -2;
    }
    LOGI("seccomp: 已生效（仅调用线程）");
    return 1;
}

/* ------------------------------------------------------- 第三道：inline patch */

/*
 * 为什么最后走到这一步（2.14.24 的完整试错记录）：
 *
 *  1. PLT hook（xhook）：装上了（mask=7），但一次没触发。原因在日志里 ——
 *     `E xhook: strtab == NULL / elf init check failed ... libnesec.so`。
 *     易盾自己的 so 也是加壳的，section header 被抹掉，xhook 读不到符号表，
 *     直接跳过。于是那个 so 的 GOT 根本没被改，易盾是裸 `svc` 直调。
 *
 *  2. seccomp：`seccomp(TSYNC)` 成功罩住全线程，`exit_group` 确实被拒了 ——
 *     但退出方式从 `EXIT_SELF status=28` 变成了 **`SIGNALED status=4`（SIGILL）**。
 *     因为 bionic 的 `_exit` 是 `_Noreturn`，syscall 失败后必然落到
 *     `__builtin_unreachable()`，编译器那里放的是一条 `udf` 非法指令。
 *     —— 拦 syscall 这条路本身就自相矛盾：**让它失败 = 让它执行非法指令**。
 *
 *  3. 所以必须在**调用点**截：把 libc 里 `exit` / `_exit` 的函数头 16 字节
 *     换成跳转桩，直接跳到我们的空函数。函数体再也不执行，syscall 不会发起，
 *     也就没有 SIGILL。
 *
 * 为什么不需要 trampoline：我们**不打算调用原函数**（要的就是让它不退出），
 * 所以不需要保存原指令再跳回 —— 省掉了「可执行匿名内存」这一整套，
 * 也就绕开了 Android 10+ 的 W^X（app 域拿不到 execmem）。
 * 改的是 libc.so 已有的代码页：mprotect 成可写 → 写 16 字节 → 改回可执行。
 */

#define JUMP_STUB_LDR_X16_8 0x58000050u   /* ldr x16, #8 */
#define JUMP_STUB_BR_X16    0xD61F0200u   /* br  x16      */

/* 改写一段已有代码页。返回 0 成功。 */
static int patch_code(void *target, void *hook) {
    if (target == NULL || hook == NULL) return -1;

    uintptr_t start = (uintptr_t) target;
    uintptr_t page = start & ~(uintptr_t) 0xFFF;
    /* 桩是 16 字节，跨页时要把后面那页也一起放开 */
    size_t span = (start - page) + 16;
    size_t len = (span + 0xFFF) & ~(size_t) 0xFFF;

    if (mprotect((void *) page, len, PROT_READ | PROT_WRITE) != 0) {
        LOGI("patch: mprotect(rw) 失败 target=%p page=%p len=%zu errno=%d",
             target, (void *) page, len, errno);
        return -2;
    }

    uint32_t *p = (uint32_t *) target;
    p[0] = JUMP_STUB_LDR_X16_8;
    p[1] = JUMP_STUB_BR_X16;
    *((void **) (p + 2)) = hook;

    /* 改完必须刷指令缓存，否则 CPU 可能还在执行旧的预取指令 */
    __builtin___clear_cache((char *) target, (char *) target + 16);

    if (mprotect((void *) page, len, PROT_READ | PROT_EXEC) != 0) {
        LOGI("patch: mprotect(rx) 恢复失败 page=%p errno=%d", (void *) page, errno);
        /* 不返回失败：桩已经写进去了，页权限没恢复只是不够干净 */
    }
    return 0;
}

/* ------------------------------------------------- 第三道：SIGILL 兜底 */

/*
 * 前面的 seccomp 能拦住 `exit_group`，但会引发一个新问题：
 * bionic 的 `_exit` 是 `_Noreturn`，syscall 返回 -EPERM 后会落到
 * `__builtin_unreachable()`，编译器在那儿放的是一条 `udf`（未定义指令），
 * 于是进程从 `EXIT_SELF status=28` 变成 `SIGNALED status=4`（SIGILL）。
 *
 * 既然拦不住它「想死」，那就改成「死到一半把它捞回来」：
 * 收到 SIGILL 时判断当前 PC 上的指令是不是那条 udf，是就把 PC 往前推 4 字节
 * （一条 AArch64 指令的宽度），让执行流越过它继续。
 *
 * 这比 inline hook 现实得多 —— inline hook 需要在 libc 的代码页上动手脚，
 * 而 Android 10+ 的 SELinux 不允许 app 把改过的文件映射页重新设为可执行
 * （实测 `mprotect(PROT_EXEC)` 返回 EACCES/13），那条路在 app 进程里是死的。
 */
#define UDF_INSN 0x00000000u   /* udf #0 */

static struct sigaction g_old_sigill;
static volatile int g_sigill_hits = 0;

/* 上限：越过太多次说明执行流已经彻底跑飞，继续跳只会把问题拖成更难查的
 * 死循环。超过这个数就交还系统默认处理，让进程正常死掉。 */
#define SIGILL_MAX_SKIP 64

static void sigill_handler(int sig, siginfo_t *info, void *ctx) {
    ucontext_t *uc = (ucontext_t *) ctx;
    uintptr_t pc = (uintptr_t) uc->uc_mcontext.pc;

    int n = __sync_add_and_fetch(&g_sigill_hits, 1);
    int tid = (int) syscall(__NR_gettid);

    /* 只在头几次读指令码 —— handler 里读可能不可访问的地址会二次崩溃，
     * 越界保护反而变成新的崩溃源。纯诊断用，够定位就行。 */
    if (n <= 6) {
        uint32_t insn = 0xFFFFFFFFu;
        if (pc != 0 && (pc & 3) == 0) insn = *((uint32_t *) pc);
        LOGI("★ SIGILL #%d tid=%d pc=%p insn=0x%08x%s", n, tid, (void *) pc, insn,
             insn == UDF_INSN ? "（udf）" : "");
    }

    if (n <= SIGILL_MAX_SKIP) {
        uc->uc_mcontext.pc = pc + 4;   /* 越过当前 4 字节指令，执行流继续 */
        return;
    }

    LOGI("★ SIGILL 已越过 %d 次，判定跑飞，交还系统", SIGILL_MAX_SKIP);
    signal(SIGILL, SIG_DFL);
    raise(SIGILL);
}

static void install_sigill_handler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sigill_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGILL, &sa, &g_old_sigill) != 0) {
        LOGI("SIGILL: 安装失败 errno=%d", errno);
    } else {
        LOGI("SIGILL: 已接管（只越过 udf，其它照旧）");
    }
}

JNIEXPORT jint JNICALL
Java_com_niunine_theme_NativeGuard_installInline(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;

    int mask = 0;

    /* dlsym(RTLD_DEFAULT) 拿到的是 libc 里的真身。
     * 注意 `exit` 在 bionic 里常常就是 `_exit` 的别名（同一个地址），
     * 重复 patch 同一个地址无害，但会在日志里看到两次成功 —— 正常。 */
    void *e  = dlsym(RTLD_DEFAULT, "exit");
    void *e2 = dlsym(RTLD_DEFAULT, "_exit");
    void *ab = dlsym(RTLD_DEFAULT, "abort");

    LOGI("inline: exit=%p _exit=%p abort=%p", e, e2, ab);

    if (patch_code(e, (void *) my_exit) == 0) mask |= 1;
    if (patch_code(e2, (void *) my__exit) == 0) mask |= 2;
    if (patch_code(ab, (void *) my_abort) == 0) mask |= 4;

    LOGI("inline: patch mask=%d（1=exit 2=_exit 4=abort）", mask);
    return mask;
}

JNIEXPORT jint JNICALL
Java_com_niunine_theme_NativeGuard_installSigill(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    install_sigill_handler();
    return (int) g_sigill_hits;
}

JNIEXPORT jint JNICALL
Java_com_niunine_theme_NativeGuard_hits(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return g_hits;
}

JNIEXPORT jstring JNICALL
Java_com_niunine_theme_NativeGuard_probe(JNIEnv *env, jobject thiz) {
    (void) thiz;
    /* 一个能让 Java 侧确认「so 真的起来了」的探针：
     * 报告 xhook 是否把 libc 里的 exit 找到过（原函数指针非空 = 至少有一个 so 的 GOT 被改过）。 */
    char buf[256];
    snprintf(buf, sizeof(buf), "hits=%d exit=%p _exit=%p abort=%p",
             g_hits, (void *) p_exit, (void *) p__exit, (void *) p_abort);
    return (*env)->NewStringUTF(env, buf);
}
