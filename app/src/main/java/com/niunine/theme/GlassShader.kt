package com.niunine.theme

/**
 * 液态玻璃的 AGSL（Android 13+）—— **2.18.5 按新参考包「酷安液态玻璃底栏」移植；
 * 2.18.8 并入方案 B（Kyant0/AndroidLiquidGlass · Backdrop 2.0.2）的算法**。
 *
 * ===== 2.18.5 的对照（保留作底稿）=====
 *
 * 参考包（`/Users/liu/Downloads/酷安液态玻璃底栏.zip`，作者画心人 · MIT）是一整个 WebGL
 * 片元着色器画完「信息流 → 底栏玻璃 → 选中胶囊 → 图标 → 透镜」。反推到 AGSL：
 *
 * | 部分 | 参考包做法 | 2.18.5 对应 |
 * |---|---|---|
 * | 底栏阴影 | `col *= 1 - uShadow*(1 - smoothstep(-4,20,ds))`，形状下移 6px | `uShadow` + `uShadowR`，形状下移 0.33R |
 * | 折射带宽 | **固定 12px**：`t = clamp(-d/12,0,1)` | `uBezel = 12dp` |
 * | 折射衰减 | `k = pow(1-t, 2.0)`，位移 `-n*k*barRefr(6)` | 指数 2.0、`uRefr = 6dp` |
 * | 底栏染色 | `mix(g, uTint, 0.66)`，浅色 `(0.97,0.97,0.98)` / 深色 `(0.09,0.09,0.10)` | `uTint/uTintA = 0.66` |
 * | 选中胶囊 | 灰色实心 `(0.84,0.84,0.87)` | [DockDropletView] 直接实心画 |
 * | 外沿亮线 | `rim = 1 - smoothstep(0,1.4,-d)`，`mix(白, rim*uRim*(0.2+0.6*lt))` | `uRimW = 1.4dp`、`uRimB = 0` |
 * | 外侧暗描边 / 斜面棱 | 没有 | `uEdge = 0`、`uLift = 0` |
 *
 * ===== 2.18.8：并入方案 B 的四处算法（纯着色器层，不改 View 结构）=====
 *
 * 方案 B 是 Compose 的 `Modifier.drawBackdrop`（GraphicsLayer + RenderEffect 链），
 * 没法塞进我们的 View/Xposed 模块，但它的 AGSL 有几个细节比 2.18.5 精细，
 * 按公式重写进本着色器（不是拷贝源码，Apache-2.0 的声明问题也一并避开）：
 *
 * 1. **法线场 `gradRR`**：在 `gradRadius = min(r*1.5, min(halfSize))` 的圆角矩形上取
 *    解析梯度，而不是在形状本身的圆角上取。长胶囊（r=28dp、半高 37dp）由此得到
 *    `gradRadius = 37dp` —— 整条中段法线纯竖直，只有两端才转向，玻璃读起来像
 *    一整块有弧度的透镜，而不是「四角磨圆的平板」。
 * 2. **折射曲线 `uCurve`**：`circleMap(x) = 1 - sqrt(1 - x*x)`，`x = 1 - t`。
 *    与 `(1-t)^2` 相比，位移在紧贴边缘处更陡（√ 跌落）、内侧更平 —— 边缘像一道
 *    玻璃棱。`uCurve = 0` 回退旧曲线，留给以后 A/B 对比。
 * 3. **色散 `uCA`**：B 的 7 次采样（红橙黄绿青蓝紫，权重 r/g 1/3.5、b 1/3、a 1/7），
 *    强度乘 `x*y/(hx*hy)` —— 只有四个角才有彩边，直边干净。旧的 2.18.5 是沿整条
 *    边缘 R/B 错开 1.6dp。
 * 4. **vibrancy（`uSat`）**：采样后先按饱和度 1.5 提色（B 的 `saturation = 1.5`
 *    ColorMatrix），再染色。取代了原来的 `uDesat`（去饱和）—— 那是 2.18.3 的残留，
 *    一直传 0，等于没开。
 * 5. **高光环 `uHi/uHiW` + 内阴影 `uInnerA/uInnerR`**：B 的 Highlight / InnerShadow
 *    是两个独立图层，这里折进同一个着色器：
 *    - 高光环：0.5dp 细白线，`abs(dot(n, 45°))` 加权（左上/右下最亮，右上/左下归零），
 *      加色混合 —— 只给「按下的选中胶囊」用；
 *    - 内阴影：形状沿 +y 偏移 `uInnerR` 后再取 SDF，`smoothstep(-R, R, dS)` 近似
 *      高斯模糊后的遮罩，把顶部内缘压暗（B：black 0.15、8dp）。
 *
 * ===== 两条硬约束（都是踩出来的）=====
 *
 * 1. **所有 uniform 必须带 `u` 前缀**：AGSL 继承 GLSL ES 3.0 的内置函数表，
 *    `uniform float refract;` 会撞 `refract(I, N, eta)`。
 * 2. **`smoothstep(e0, e1, x)` 必须 e0 < e1**：要「越靠边越大」就写
 *    `1.0 - smoothstep(0.0, w, -d)`。
 */
object GlassShader {

    const val SURFACE = """
uniform shader uBackdrop;   // 采样源（页面内容 / 底栏条带），坐标与 View 对齐
uniform float2  uBackOff;   // 采样位图原点在 View 坐标中的位置（px）
uniform float2  uBackTexel; // 一个采样像素在 View 坐标中的边长（px）；<=1.5 表示 1:1 无需插值
uniform float2  uSize;      // 形状尺寸（px）
uniform float   uRadius;    // 形状圆角（px），>= min(uSize)/2 就是胶囊
uniform float2  uCenter;    // 形状中心（View 坐标）
uniform float   uShadow;    // 形状外阴影强度 0..1（参考：浅色 .14 / 深色 .40）
uniform float   uShadowR;   // 阴影扩散半径（px）
uniform float   uMag;       // 放大倍数（1 = 不放大）
uniform float   uRefr;      // 边缘折射位移（px）
uniform float   uBezel;     // 边缘折射作用带宽度（px）
uniform float   uCA;        // 色散倍率（相对折射位移；0 = 无色散）
uniform float   uCurve;     // 折射曲线：0 = (1-t)^2，1 = circleMap（方案 B）
uniform float3  uTint;      // 玻璃染色
uniform float   uTintA;     // 染色强度 0..1（参考 .66）
uniform float   uWhite;     // 磨砂白层强度 0..1（参考 0）
uniform float   uRim;       // 内缘高光强度（底栏用）
uniform float   uRimW;      // 内缘高光宽度（px）
uniform float   uRimB;      // 0 = 底栏（无背光项）；1 = 透镜（启用 rb 与 base .25）
uniform float   uEdge;      // 透镜暗边强度（浅色下 A*.35）
uniform float   uSat;       // 饱和度（1 = 原样，1.5 = 方案 B 的 vibrancy）
uniform float   uLift;      // 竖向明暗落差（参考 0）
uniform float   uGain;      // 整体增益
uniform float   uAdd;       // 整体加亮
uniform float   uAlpha;     // 整体出现程度 0..1（透镜淡入）
uniform float   uHi;        // 外沿白高光环强度（方案 B Highlight，加色）
uniform float   uHiW;       // 高光环宽度（px）
uniform float   uInnerA;    // 内阴影强度（方案 B InnerShadow）
uniform float   uInnerR;    // 内阴影半径 / 下移偏移（px）

float sdRR(float2 p, float2 hs, float r) {
    float2 q = abs(p) - hs + r;
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

// 方案 B 的解析法线场：在半径 gradRadius 的圆角矩形上取梯度。
// gradRadius 越大，直边中段越接近纯轴向法线（长胶囊整段都是竖直的）。
float2 gradRR(float2 p, float2 hs, float r) {
    float2 c = abs(p) - (hs - float2(r));
    if (c.x >= 0.0 || c.y >= 0.0) {
        return sign(p) * normalize(max(c, float2(0.0)));
    }
    float gx = step(c.y, c.x);
    return sign(p) * float2(gx, 1.0 - gx);
}

// 2.21.3：低分辨率采样位图的手动双线性。
// RuntimeShader 的 child shader 采样是最近邻（Paint.isFilterBitmap 管不到它），
// sampleScale 降到 0.12~0.2 时直接 eval 会放大成马赛克。这里自己取 4 个纹素做插值；
// 高分辨率源（透镜条带，uBackTexel≈1）走原来的单次 eval，不增加开销。
half4 sampleTex(float2 p) {
    if (uBackTexel.x <= 1.5 && uBackTexel.y <= 1.5) return uBackdrop.eval(p);
    float2 b = (p - uBackOff) / max(uBackTexel, float2(0.0001));
    float2 v = b - 0.5;
    float2 i = floor(v);
    float2 f = v - i;
    float2 o = uBackOff + (i + 0.5) * uBackTexel;
    half4 c00 = uBackdrop.eval(o);
    half4 c10 = uBackdrop.eval(o + float2(uBackTexel.x, 0.0));
    half4 c01 = uBackdrop.eval(o + float2(0.0, uBackTexel.y));
    half4 c11 = uBackdrop.eval(o + uBackTexel);
    return mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
}

half4 main(float2 coord) {
    float2 hs = uSize * 0.5;
    float2 p  = coord - uCenter;
    float  r  = min(uRadius, min(hs.x, hs.y));
    float  d  = sdRR(p, hs, r);

    // ---------------- 形状外：阴影（参考：形状下移 0.33R 再量距离） ----------------
    float2 shP = p - float2(0.0, uShadowR * 0.33);
    float  ds  = sdRR(shP, hs, r);
    float  sa  = uShadow * (1.0 - smoothstep(-uShadowR * 0.25, uShadowR, ds));
    sa = clamp(sa, 0.0, 1.0);

    // 超出阴影可达范围直接丢弃
    if (d > max(uShadowR * 1.4, 2.0)) return half4(0.0);

    // 抗锯齿覆盖度：1px 之内从 1 落到 0
    float cov = clamp(0.5 - d, 0.0, 1.0) * uAlpha;
    if (cov <= 0.001) {
        return half4(0.0, 0.0, 0.0, half(clamp(sa * uAlpha, 0.0, 1.0)));
    }

    // ---------------- 法线场（2.18.8：gradRadius = min(r*1.5, min(hs))） ----------------
    float  gradR = min(r * 1.5, min(hs.x, hs.y));
    float2 n = gradRR(p, hs, gradR);

    // ---------------- 形状内：折射采样 ----------------
    // 2.18.8：t 仍是「离边缘多远 / 作用带宽度」，衰减曲线可选：
    //   旧：k = (1-t)^2（参考包）
    //   新：k = circleMap(1-t) = 1 - sqrt(1 - (1-t)^2)（方案 B）
    float t  = clamp(-d / max(uBezel, 1.0), 0.0, 1.0);
    float kq = (1.0 - t) * (1.0 - t);
    float x  = 1.0 - t;
    float kc = 1.0 - sqrt(max(0.0, 1.0 - x * x));
    float k  = mix(kq, kc, uCurve);

    float2 q   = uCenter + (coord - uCenter) / max(uMag, 0.001);
    float2 off = -n * k * uRefr;

    float3 v;
    if (uCA > 0.001 && uRefr > 0.001) {
        // 方案 B 的 7 采样色散：沿折射方向等分偏移，对角权重 (x*y)/(hx*hy)
        // 让色散只在四角出现；r/g/b 三通道各自加权归一（和均为 1）。
        float2 dsp = off * uCA * ((p.x * p.y) / max(hs.x * hs.y, 1.0));
        half4 sR = sampleTex(q + off + dsp);
        half4 sO = sampleTex(q + off + dsp * 0.6666667);
        half4 sY = sampleTex(q + off + dsp * 0.3333333);
        half4 sG = sampleTex(q + off);
        half4 sC = sampleTex(q + off - dsp * 0.3333333);
        half4 sB = sampleTex(q + off - dsp * 0.6666667);
        half4 sP = sampleTex(q + off - dsp);
        v = float3(
            float(sR.r) / 3.5 + float(sO.r) / 3.5 + float(sY.r) / 3.5 + float(sP.r) / 7.0,
            float(sO.g) / 7.0 + float(sY.g) / 3.5 + float(sG.g) / 3.5 + float(sC.g) / 3.5,
            float(sC.b) / 3.0 + float(sB.b) / 3.0 + float(sP.b) / 3.0
        );
    } else {
        half4 base = sampleTex(q + off);
        v = float3(float(base.r), float(base.g), float(base.b));
    }

    // ---------------- 着色（vibrancy → 染色 → 明暗 → 增益） ----------------
    float lum = dot(v, float3(0.299, 0.587, 0.114));
    v = mix(float3(lum), v, uSat);
    v = mix(v, float3(1.0), uWhite);
    v = mix(v, uTint, uTintA);

    float gy = clamp((coord.y - (uCenter.y - hs.y)) / max(uSize.y, 1.0), 0.0, 1.0);
    v += (-0.004 - 0.020 * gy) * uLift;

    v = v * uGain + uAdd;

    // 底栏外沿高光：法线朝上最亮、朝下反光次之。
    float rim = 1.0 - smoothstep(0.0, max(uRimW, 0.5), -d);
    float lt  = clamp(dot(n, normalize(float2(-0.4, -1.0))), 0.0, 1.0);
    float rb  = clamp(dot(n, normalize(float2(0.4, 1.0))), 0.0, 1.0);
    v = mix(v, float3(1.0), rim * uRim * (0.20 + 0.05 * uRimB + 0.60 * lt + 0.35 * rb * uRimB));

    // 透镜暗边（旧透镜用；2.18.8 的按下透镜已改由内阴影表现，传 0）
    float dark = uEdge * (1.0 - smoothstep(0.0, max(uRimW * 1.375, 1.0), -d)) * (1.0 - lt);
    v = mix(v, float3(0.35), dark);

    // 方案 B 的高光环：0.5dp 细白线，|dot(法线, 45°)| 加权，加色
    if (uHi > 0.001) {
        float hi = 1.0 - smoothstep(0.0, max(uHiW, 0.5), -d);
        float ha = abs(dot(n, float2(0.70710678, 0.70710678)));
        v += float3(hi * ha * uHi);
    }

    // 方案 B 的内阴影：形状沿 +y 偏移 uInnerR，顶部内缘一道暗带
    if (uInnerA > 0.001) {
        float dS = sdRR(p - float2(0.0, uInnerR), hs, r);
        float bR = max(uInnerR, 0.5);
        float sh = smoothstep(-bR, bR, dS);
        v = mix(v, float3(0.0), clamp(uInnerA * sh, 0.0, 1.0));
    }

    // ---------------- 合成（预乘输出） ----------------
    float A = clamp(cov + sa * uAlpha * (1.0 - cov), 0.0, 1.0);
    half3 pm = half3(clamp(v, 0.0, 1.0)) * half(cov);
    return half4(pm, half(A));
}
"""
}
