package com.extrapfg.app.engine

/**
 * Multi-scale GLSL ES 3.00 shader suite for real-time zero-buffer frame extrapolation.
 *
 * All intermediate motion-vector and pyramid textures use guaranteed-renderable GL_RGBA8
 * with non-linear signed sqrt encoding, delivering < 0.05 px precision near zero motion
 * while covering large fast-pan shifts (±8% of screen width/height per source frame) with
 * zero dependency on optional half-float renderbuffer extensions.
 */
object ExtrapolationShaders {

    /**
     * Fullscreen single-triangle vertex shader using gl_VertexID (zero VBO allocations).
     */
    const val FULLSCREEN_VERTEX = """#version 300 es
precision highp float;
out vec2 vUv;
void main() {
    float x = float((gl_VertexID & 1) << 2);
    float y = float((gl_VertexID & 2) << 1);
    vUv = vec2(x * 0.5, y * 0.5);
    gl_Position = vec4(x - 1.0, y - 1.0, 0.0, 1.0);
}
"""

    /**
     * Ingest pass for zero-copy Android SurfaceTexture (GL_TEXTURE_EXTERNAL_OES).
     */
    const val INGEST_OES_FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec2 uv = (uTexMatrix * vec4(vUv, 0.0, 1.0)).xy;
    fragColor = vec4(texture(uTex, uv).rgb, 1.0);
}
"""

    /**
     * Ingest pass for standard 2D texture sources (Demo benchmark / offscreen FBO).
     */
    const val INGEST_2D_FRAGMENT = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uTex, vUv).rgb, 1.0);
}
"""

    /**
     * Builds luma + Sobel-lite spatial gradients + high-contrast HUD edge score in RGBA8.
     *  .r = luminance [0, 1]
     *  .g = gradX signed encoded around 0.5
     *  .b = gradY signed encoded around 0.5
     *  .a = local contrast / edge sharpness indicator for Static HUD Guard
     */
    const val LUMA_GRAD_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform vec2 uTexelSize;
in vec2 vUv;
out vec4 fragColor;

float lum(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
    vec2 e = uTexelSize;
    float c  = lum(texture(uTex, vUv).rgb);
    float l  = lum(texture(uTex, vUv + vec2(-e.x, 0.0)).rgb);
    float r  = lum(texture(uTex, vUv + vec2( e.x, 0.0)).rgb);
    float d  = lum(texture(uTex, vUv + vec2(0.0, -e.y)).rgb);
    float u  = lum(texture(uTex, vUv + vec2(0.0,  e.y)).rgb);

    float gx = (r - l) * 0.5;
    float gy = (u - d) * 0.5;
    float gradMag = length(vec2(gx, gy));
    float maxDiff = max(max(abs(c - l), abs(c - r)), max(abs(c - d), abs(c - u)));
    float contrast = clamp(gradMag * 3.0 + maxDiff * 1.5, 0.0, 1.0);

    fragColor = vec4(
        clamp(c, 0.0, 1.0),
        clamp(gx * 2.0 + 0.5, 0.0, 1.0),
        clamp(gy * 2.0 + 0.5, 0.0, 1.0),
        contrast
    );
}
"""

    /**
     * Downsamples an already-computed luma-grad level by 2x using 4-tap bilinear box filter.
     */
    const val LUMA_DOWNSAMPLE_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform vec2 uTexelSize;
in vec2 vUv;
out vec4 fragColor;

void main() {
    vec2 o = uTexelSize * 0.5;
    vec4 s0 = texture(uTex, vUv + vec2(-o.x, -o.y));
    vec4 s1 = texture(uTex, vUv + vec2( o.x, -o.y));
    vec4 s2 = texture(uTex, vUv + vec2(-o.x,  o.y));
    vec4 s3 = texture(uTex, vUv + vec2( o.x,  o.y));
    vec4 avg = (s0 + s1 + s2 + s3) * 0.25;
    avg.a = max(max(s0.a, s1.a), max(s2.a, s3.a));
    fragColor = avg;
}
"""

    /**
     * Shared GLSL helpers for non-linear signed motion vector packing inside RGBA8.
     */
    private const val MV_CODEC_SNIPPET = """
const float MAX_MV_UV = 0.085;

vec2 encodeMV(vec2 mv) {
    vec2 n = clamp(mv / MAX_MV_UV, -1.0, 1.0);
    return sign(n) * sqrt(abs(n)) * 0.5 + 0.5;
}

vec2 decodeMV(vec2 enc) {
    vec2 s = enc * 2.0 - 1.0;
    return sign(s) * (s * s) * MAX_MV_UV;
}
"""

    /**
     * Coarse Motion Estimation (1/8 resolution).
     * Finds displacement mv such that prev(uv - mv) ≈ curr(uv).
     * Therefore forward velocity from t to t+alpha is +mv.
     */
    const val MOTION_COARSE_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uCurrLuma;
uniform sampler2D uPrevLuma;
uniform sampler2D uPrevMv;
uniform vec2 uTexelSize;
uniform int uSearchScale;
uniform int uHasPrevMv;
in vec2 vUv;
out vec4 fragColor;
$MV_CODEC_SNIPPET

float blockError(vec2 uv, vec2 mv) {
    vec2 pBase = uv - mv;
    if (pBase.x < 0.0 || pBase.x > 1.0 || pBase.y < 0.0 || pBase.y > 1.0) {
        return 2.5;
    }
    float err = 0.0;
    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            vec2 off = vec2(float(i), float(j)) * uTexelSize;
            vec4 c = texture(uCurrLuma, clamp(uv + off, 0.0, 1.0));
            vec4 p = texture(uPrevLuma, clamp(pBase + off, 0.0, 1.0));
            vec3 d = abs(c.rgb - p.rgb);
            float w = (i == 0 && j == 0) ? 2.0 : 1.0;
            err += (d.r * 1.4 + d.g * 0.7 + d.b * 0.7) * w;
        }
    }
    return err / 10.0;
}

void main() {
    vec2 bestMv = vec2(0.0);
    float zeroErr = blockError(vUv, vec2(0.0));
    float bestErr = zeroErr;

    if (uHasPrevMv == 1) {
        vec2 tempMv = decodeMV(texture(uPrevMv, vUv).rg);
        float tErr = blockError(vUv, tempMv) + 0.004;
        if (tErr < bestErr) {
            bestErr = tErr;
            bestMv = tempMv;
        }
    }

    float baseStep = float(uSearchScale);
    vec2 dirs[8] = vec2[8](
        vec2( 1.0,  0.0), vec2(-1.0,  0.0),
        vec2( 0.0,  1.0), vec2( 0.0, -1.0),
        vec2( 1.0,  1.0), vec2(-1.0,  1.0),
        vec2( 1.0, -1.0), vec2(-1.0, -1.0)
    );

    // Wide ring search for fast pans/racing games
    for (int r = 1; r <= 3; r++) {
        float radius = float(r) * baseStep * 1.15;
        vec2 anchor = bestMv;
        for (int k = 0; k < 8; k++) {
            vec2 cand = anchor + dirs[k] * uTexelSize * radius;
            if (length(cand) > MAX_MV_UV) continue;
            float e = blockError(vUv, cand) + length(cand) * 0.06;
            if (e < bestErr) {
                bestErr = e;
                bestMv = cand;
            }
        }
    }

    // Fine 1-texel polish around winner
    vec2 anchor2 = bestMv;
    for (int k = 0; k < 8; k++) {
        vec2 cand = anchor2 + dirs[k] * uTexelSize;
        float e = blockError(vUv, cand) + length(cand) * 0.05;
        if (e < bestErr) {
            bestErr = e;
            bestMv = cand;
        }
    }

    float conf = clamp(1.0 - bestErr * 3.8, 0.0, 1.0);
    fragColor = vec4(encodeMV(bestMv), conf, clamp(zeroErr * 3.0, 0.0, 1.0));
}
"""

    /**
     * Hierarchical Motion Refinement (1/4 and 1/2 resolution).
     * Tests parent pyramid MV, 4-neighbor spatial candidates (edge-preserving!),
     * temporal warm-start MV, diamond local polish, optional 1-step Lucas-Kanade
     * sub-pixel solver, and Static HUD Protection.
     */
    const val MOTION_REFINE_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uCurrLuma;
uniform sampler2D uPrevLuma;
uniform sampler2D uParentMv;
uniform sampler2D uPrevMv;
uniform vec2 uTexelSize;
uniform float uRadius;
uniform float uHudGuard;
uniform int uEnableSubpixel;
uniform int uHasPrevMv;
in vec2 vUv;
out vec4 fragColor;
$MV_CODEC_SNIPPET

float patchError(vec2 uv, vec2 mv) {
    vec2 pBase = uv - mv;
    if (pBase.x < 0.0 || pBase.x > 1.0 || pBase.y < 0.0 || pBase.y > 1.0) {
        return 2.5;
    }
    vec2 o = uTexelSize;
    float err = 0.0;
    vec4 cc = texture(uCurrLuma, uv);
    vec4 pc = texture(uPrevLuma, pBase);
    vec3 dc = abs(cc.rgb - pc.rgb);
    err += (dc.r * 1.5 + dc.g * 0.7 + dc.b * 0.7) * 2.0;

    vec2 taps[4] = vec2[4](vec2(-o.x, 0.0), vec2(o.x, 0.0), vec2(0.0, -o.y), vec2(0.0, o.y));
    for (int i = 0; i < 4; i++) {
        vec4 c = texture(uCurrLuma, clamp(uv + taps[i], 0.0, 1.0));
        vec4 p = texture(uPrevLuma, clamp(pBase + taps[i], 0.0, 1.0));
        vec3 d = abs(c.rgb - p.rgb);
        err += d.r * 1.3 + d.g * 0.6 + d.b * 0.6;
    }
    return err / 6.0;
}

void main() {
    vec4 centerCurr = texture(uCurrLuma, vUv);
    float zeroErr = patchError(vUv, vec2(0.0));
    vec2 bestMv = vec2(0.0);
    float bestErr = zeroErr;

    // Candidate 1..5: Edge-preserving cross sampling from parent pyramid MV
    vec2 pOff = uTexelSize * 2.5;
    vec2 parentCands[5] = vec2[5](
        vec2(0.0, 0.0),
        vec2(-pOff.x, 0.0), vec2(pOff.x, 0.0),
        vec2(0.0, -pOff.y), vec2(0.0, pOff.y)
    );
    for (int i = 0; i < 5; i++) {
        vec2 cand = decodeMV(texture(uParentMv, clamp(vUv + parentCands[i], 0.0, 1.0)).rg);
        float e = patchError(vUv, cand) + length(cand) * 0.035;
        if (e < bestErr) {
            bestErr = e;
            bestMv = cand;
        }
    }

    // Temporal warm-start candidate
    if (uHasPrevMv == 1) {
        vec2 tempCand = decodeMV(texture(uPrevMv, vUv).rg);
        float e = patchError(vUv, tempCand) + 0.003;
        if (e < bestErr) {
            bestErr = e;
            bestMv = tempCand;
        }
    }

    // Local diamond refinement
    vec2 anchor = bestMv;
    vec2 diam[8] = vec2[8](
        vec2( 1.0,  0.0), vec2(-1.0,  0.0),
        vec2( 0.0,  1.0), vec2( 0.0, -1.0),
        vec2( 0.7,  0.7), vec2(-0.7,  0.7),
        vec2( 0.7, -0.7), vec2(-0.7, -0.7)
    );
    for (int i = 0; i < 8; i++) {
        vec2 cand = anchor + diam[i] * uTexelSize * uRadius;
        if (length(cand) > MAX_MV_UV) continue;
        float e = patchError(vUv, cand) + length(cand) * 0.03;
        if (e < bestErr) {
            bestErr = e;
            bestMv = cand;
        }
    }

    // Optional 1-step sub-pixel Lucas-Kanade optical flow polish
    if (uEnableSubpixel == 1) {
        vec2 pUv = clamp(vUv - bestMv, 0.0, 1.0);
        float ix = (centerCurr.g - 0.5) * 0.5;
        float iy = (centerCurr.b - 0.5) * 0.5;
        float it = centerCurr.r - texture(uPrevLuma, pUv).r;
        float denom = ix * ix + iy * iy + 0.0035;
        vec2 lkDelta = vec2(ix, iy) * (it / denom);
        float maxStep = max(uTexelSize.x, uTexelSize.y) * 1.1;
        float lkLen = length(lkDelta);
        if (lkLen > maxStep) lkDelta *= (maxStep / lkLen);
        vec2 lkCand = clamp(bestMv + lkDelta * 0.65, -MAX_MV_UV, MAX_MV_UV);
        float lkErr = patchError(vUv, lkCand) + length(lkCand) * 0.03;
        if (lkErr < bestErr) {
            bestErr = lkErr;
            bestMv = lkCand;
        }
    }

    // Static HUD / sharp text protection:
    // If local edge contrast is high and zero-motion residual is tiny, lock MV to 0.
    float hudMask = 0.0;
    if (uHudGuard > 0.01) {
        float staticScore = smoothstep(0.055, 0.010, zeroErr) * smoothstep(0.28, 0.65, centerCurr.a);
        hudMask = clamp(staticScore * uHudGuard, 0.0, 1.0);
        if (hudMask > 0.35 && zeroErr <= bestErr + 0.018) {
            bestMv = mix(bestMv, vec2(0.0), hudMask);
            bestErr = mix(bestErr, zeroErr, hudMask);
        }
    }

    float conf = clamp(1.0 - bestErr * 4.2, 0.0, 1.0);
    fragColor = vec4(encodeMV(bestMv), conf, hudMask);
}
"""

    /**
     * Computes damped per-pixel acceleration a_t = v_t - v_{t-1} for quadratic extrapolation.
     */
    const val ACCEL_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uCurrMv;
uniform sampler2D uPrevMv;
in vec2 vUv;
out vec4 fragColor;
$MV_CODEC_SNIPPET

void main() {
    vec4 cData = texture(uCurrMv, vUv);
    vec4 pData = texture(uPrevMv, vUv);
    vec2 vCurr = decodeMV(cData.rg);
    vec2 vPrev = decodeMV(pData.rg);
    vec2 accel = vCurr - vPrev;
    // Reject sudden reversals/discontinuities so scene cuts or occlusions don't overshoot
    float maxAccel = 0.018;
    float aLen = length(accel);
    if (aLen > maxAccel) {
        accel = vec2(0.0);
    }
    float consistency = cData.b * pData.b;
    fragColor = vec4(encodeMV(accel * consistency), consistency, cData.a);
}
"""

    /**
     * Zero-buffer Full Frame Extrapolation output pass.
     * Supports:
     *  - Stall-free GPU Scene-Cut detection (sparse 4x4 grid on 1/8 luma pyramid)
     *  - 2-iteration fixed-point backward gather + foreground lead-edge capture
     *  - Optional quadratic kinematic acceleration term
     *  - Disocclusion / edge-border safety blending back to real frame F_t
     *  - Optional lightweight CAS-style sharpening in Sharp Quality profile
     *  - Optional Interpolation comparison mode (+1 frame lag)
     *  - 4 debug views (Final, A/B Split, Optical Flow HSV, Confidence Heatmap)
     */
    const val EXTRAPOLATE_FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uCurrColor;
uniform sampler2D uPrevColor;
uniform sampler2D uCurrLumaEighth;
uniform sampler2D uPrevLumaEighth;
uniform sampler2D uMvTex;
uniform sampler2D uAccelTex;
uniform vec2 uOutputTexelSize;
uniform vec2 uFlowTexelSize;
uniform float uAlpha;
uniform float uAccelDamp;
uniform float uSplitPos;
uniform int uUseQuadratic;
uniform int uUseSharpen;
uniform int uSceneCutGuard;
uniform int uInterpMode;
uniform int uDebugView;
in vec2 vUv;
out vec4 fragColor;
$MV_CODEC_SNIPPET

vec3 sharpenCAS(sampler2D tex, vec2 uv, vec3 center) {
    vec2 e = uOutputTexelSize;
    vec3 l = texture(tex, clamp(uv + vec2(-e.x, 0.0), 0.0, 1.0)).rgb;
    vec3 r = texture(tex, clamp(uv + vec2( e.x, 0.0), 0.0, 1.0)).rgb;
    vec3 d = texture(tex, clamp(uv + vec2(0.0, -e.y), 0.0, 1.0)).rgb;
    vec3 u = texture(tex, clamp(uv + vec2(0.0,  e.y), 0.0, 1.0)).rgb;
    vec3 mn = min(center, min(min(l, r), min(d, u)));
    vec3 mx = max(center, max(max(l, r), max(d, u)));
    vec3 blur = (l + r + d + u) * 0.25;
    vec3 highPass = center - blur;
    // Gentle edge-safe sharpening without ringing
    return clamp(center + highPass * 0.42, mn, mx);
}

vec3 hsvToRgb(float h, float s, float v) {
    vec3 k = vec3(1.0, 2.0 / 3.0, 1.0 / 3.0);
    vec3 p = abs(fract(vec3(h) + k) * 6.0 - 3.0);
    return v * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), s);
}

float detectSceneCut() {
    if (uSceneCutGuard == 0) return 0.0;
    float sumDiff = 0.0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 gUv = (vec2(float(i), float(j)) + 0.5) * 0.25;
            float c = texture(uCurrLumaEighth, gUv).r;
            float p = texture(uPrevLumaEighth, gUv).r;
            sumDiff += abs(c - p);
        }
    }
    float avg = sumDiff / 16.0;
    return smoothstep(0.22, 0.34, avg);
}

vec4 fetchFilteredMv(vec2 uv) {
    vec2 e = uFlowTexelSize;
    vec4 c0 = texture(uMvTex, clamp(uv, 0.0, 1.0));
    vec4 c1 = texture(uMvTex, clamp(uv + vec2(-e.x, 0.0), 0.0, 1.0));
    vec4 c2 = texture(uMvTex, clamp(uv + vec2( e.x, 0.0), 0.0, 1.0));
    vec4 c3 = texture(uMvTex, clamp(uv + vec2(0.0, -e.y), 0.0, 1.0));
    vec4 c4 = texture(uMvTex, clamp(uv + vec2(0.0,  e.y), 0.0, 1.0));

    // Confidence-weighted average preserves sharp moving silhouettes
    vec2 v = decodeMV(c0.rg) * (c0.b * 2.0 + 0.25);
    float wSum = c0.b * 2.0 + 0.25;
    vec4 n[4] = vec4[4](c1, c2, c3, c4);
    for (int i = 0; i < 4; i++) {
        float w = n[i].b * 0.55;
        v += decodeMV(n[i].rg) * w;
        wSum += w;
    }
    return vec4(v / wSum, c0.b, c0.a);
}

void main() {
    vec3 rawCurr = texture(uCurrColor, vUv).rgb;
    float cutFactor = detectSceneCut();
    float effAlpha = uAlpha * (1.0 - cutFactor);

    vec4 mvInfo = fetchFilteredMv(vUv);
    vec2 v0 = mvInfo.xy;
    float conf = mvInfo.z;
    float hudMask = mvInfo.w;

    vec3 outColor = rawCurr;
    float finalConf = conf;

    if (uInterpMode == 1) {
        // Traditional interpolation comparison (+1 frame buffer delay)
        float t = clamp(effAlpha, 0.0, 1.0);
        vec2 backUv = clamp(vUv - v0 * (1.0 - t), 0.0, 1.0);
        vec2 fwdUv  = clamp(vUv + v0 * t, 0.0, 1.0);
        vec3 colPrev = texture(uPrevColor, fwdUv).rgb;
        vec3 colCurr = texture(uCurrColor, backUv).rgb;
        outColor = mix(colPrev, colCurr, t);
        if (uUseSharpen == 1) {
            outColor = mix(outColor, sharpenCAS(uCurrColor, backUv, outColor), 0.35);
        }
    } else if (effAlpha > 0.002) {
        // 2-iteration fixed-point backward gather finds the object arriving at vUv at t + alpha
        vec4 mv1 = fetchFilteredMv(vUv - v0 * effAlpha);
        vec4 mv2 = fetchFilteredMv(vUv - mv1.xy * effAlpha);

        vec2 vEff = mv2.xy;
        float hudEff = max(hudMask, mv2.w);
        float confEff = mix(mv1.z, mv2.z, 0.65);

        // Foreground lead-edge guard: prefer faster incoming vector when it is confident
        float speed0 = length(v0);
        float speed2 = length(vEff);
        if (speed0 > speed2 * 1.4 && mvInfo.z > 0.55) {
            vEff = v0;
            confEff = mvInfo.z;
        }

        // Apply Static HUD Guard damping
        vEff *= (1.0 - hudEff * 0.92);

        vec2 disp = vEff * effAlpha;
        if (uUseQuadratic == 1) {
            vec4 accData = texture(uAccelTex, clamp(vUv - vEff * effAlpha, 0.0, 1.0));
            vec2 accel = decodeMV(accData.rg);
            disp += (0.5 * effAlpha * effAlpha * uAccelDamp * accData.b) * accel;
        }

        // Border fade prevents edge stretching during fast camera pans
        float borderX = smoothstep(0.0, 0.025, vUv.x) * smoothstep(1.0, 0.975, vUv.x);
        float borderY = smoothstep(0.0, 0.025, vUv.y) * smoothstep(1.0, 0.975, vUv.y);
        vec2 srcUv = vUv - disp;
        float inBounds = step(0.0, srcUv.x) * step(srcUv.x, 1.0)
                       * step(0.0, srcUv.y) * step(srcUv.y, 1.0);
        vec2 safeUv = clamp(srcUv, 0.0, 1.0);

        vec3 warpedCurr = texture(uCurrColor, safeUv).rgb;
        if (uUseSharpen == 1) {
            warpedCurr = sharpenCAS(uCurrColor, safeUv, warpedCurr);
        }

        // Forward/backward temporal photometric consistency check for disocclusion protection
        vec2 prevUv = clamp(safeUv - vEff, 0.0, 1.0);
        vec3 refPrev = texture(uPrevColor, prevUv).rgb;
        float lumaCurr = dot(warpedCurr, vec3(0.299, 0.587, 0.114));
        float lumaPrev = dot(refPrev, vec3(0.299, 0.587, 0.114));
        float photoConsistency = 1.0 - smoothstep(0.08, 0.28, abs(lumaCurr - lumaPrev));

        float weight = clamp(confEff * (0.45 + 0.55 * photoConsistency) * inBounds * borderX * borderY, 0.0, 1.0);
        // Protect sharp HUD pixels by snapping straight to real frame
        weight *= (1.0 - hudMask * 0.9);
        outColor = mix(rawCurr, warpedCurr, weight);
        finalConf = weight;
    }

    if (uDebugView == 1) {
        // Interactive A/B Split-Screen comparison
        float lineDist = abs(vUv.x - uSplitPos);
        vec3 viewCol = (vUv.x < uSplitPos) ? rawCurr : outColor;
        float lineMask = 1.0 - smoothstep(0.0015, 0.0045, lineDist);
        float glowMask = 1.0 - smoothstep(0.004, 0.020, lineDist);
        viewCol = mix(viewCol, vec3(0.0, 0.90, 1.0), glowMask * 0.22);
        viewCol = mix(viewCol, vec3(0.90, 1.0, 1.0), lineMask);
        fragColor = vec4(viewCol, 1.0);
    } else if (uDebugView == 2) {
        // Optical flow HSV direction visualization
        float angle = atan(v0.y, v0.x + 1e-6) / 6.2831853 + 0.5;
        float mag = clamp(length(v0) / 0.035, 0.0, 1.0);
        vec3 flowCol = hsvToRgb(angle, 0.95, mag);
        fragColor = vec4(mix(outColor * 0.30, flowCol, 0.80 * smoothstep(0.03, 0.20, mag) + 0.12), 1.0);
    } else if (uDebugView == 3) {
        // Confidence, Occlusion Guard, HUD Lock & Scene-Cut Heatmap
        vec3 heat = mix(vec3(1.0, 0.65, 0.05), vec3(0.0, 0.90, 0.45), finalConf);
        heat = mix(heat, vec3(0.0, 0.85, 1.0), hudMask);
        heat = mix(heat, vec3(1.0, 0.18, 0.25), cutFactor);
        fragColor = vec4(mix(outColor * 0.42, heat, 0.62), 1.0);
    } else {
        fragColor = vec4(outColor, 1.0);
    }
}
"""

    /**
     * Built-in synthetic benchmark scene rendered at configurable low source FPS
     * (e.g. 15 / 20 / 30 FPS) to demonstrate real-time extrapolation visually.
     */
    const val DEMO_SCENE_FRAGMENT = """#version 300 es
precision highp float;
uniform float uTime;
uniform float uAspect;
uniform vec2 uTouchPos;
uniform float uTouchActive;
in vec2 vUv;
out vec4 fragColor;

float sdCircle(vec2 p, vec2 c, float r) {
    return length(p - c) - r;
}

float sdBox(vec2 p, vec2 b) {
    vec2 d = abs(p) - b;
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0);
}

void main() {
    vec2 p = vec2((vUv.x - 0.5) * uAspect, vUv.y - 0.5);
    vec3 col = vec3(0.035, 0.050, 0.085);

    // 1. Perspective racing grid moving rapidly toward camera (wide motion test)
    if (vUv.y < 0.56) {
        float depth = max(0.04, 0.56 - vUv.y);
        float z = 0.28 / depth + uTime * 3.2;
        float x = p.x / depth * 0.45;
        float gx = smoothstep(0.08, 0.0, abs(fract(x) - 0.5));
        float gz = smoothstep(0.10, 0.0, abs(fract(z) - 0.5));
        float fade = smoothstep(0.56, 0.12, vUv.y);
        vec3 road = vec3(0.04, 0.07, 0.12);
        col = mix(col, road, smoothstep(0.56, 0.50, vUv.y));
        col += vec3(0.0, 0.72, 1.0) * (gx * 0.42 + gz * 0.58) * fade;
    } else {
        // Subtle cyber horizon glow + parallax star streaks
        float horizon = exp(-abs(vUv.y - 0.56) * 18.0);
        col += vec3(0.0, 0.42, 0.72) * horizon;
        float starScroll = fract(vUv.x * 8.0 + uTime * 0.45);
        float starY = fract(vUv.y * 5.0);
        float star = smoothstep(0.025, 0.0, length(vec2(starScroll - 0.5, starY - 0.5)));
        col += vec3(0.5, 0.85, 1.0) * star * 0.45;
    }

    // 2. High-contrast sweeping checkerboard bar (classic frame-gen torture test)
    float barX = sin(uTime * 1.65) * (0.36 * uAspect);
    float barD = sdBox(p - vec2(barX, 0.12), vec2(0.065, 0.24));
    if (barD < 0.0) {
        float checker = mod(floor((p.x - barX) * 28.0) + floor((p.y - 0.12) * 28.0), 2.0);
        col = mix(vec3(0.07, 0.09, 0.14), vec3(0.95, 0.98, 1.0), checker);
    }
    col += vec3(0.0, 0.9, 1.0) * exp(-max(barD, 0.0) * 65.0) * 0.65;

    // 3. Fast rotating razor-sharp fan / rotor (curved acceleration test)
    vec2 rCenter = vec2(-0.28 * uAspect, 0.20);
    vec2 rp = p - rCenter;
    float ang = atan(rp.y, rp.x + 1e-6) + uTime * 3.8;
    float rad = length(rp);
    float blade = smoothstep(0.24, 0.0, abs(sin(ang * 2.0))) * step(rad, 0.14) * step(0.024, rad);
    col = mix(col, vec3(0.0, 0.92, 0.48), blade * 0.95);
    col = mix(col, vec3(0.95, 0.98, 1.0), smoothstep(0.024, 0.018, rad));

    // 4. Bouncing high-contrast spheres (occlusion crossing test)
    vec2 b1 = vec2(cos(uTime * 2.1) * 0.34 * uAspect, 0.02 + abs(sin(uTime * 2.9)) * 0.24);
    float d1 = sdCircle(p, b1, 0.055);
    if (d1 < 0.0) {
        vec2 n = (p - b1) / 0.055;
        float spec = pow(max(0.0, dot(normalize(vec3(n, 0.7)), normalize(vec3(-0.4, 0.6, 0.7)))), 14.0);
        col = vec3(1.0, 0.28, 0.42) * (0.45 + 0.55 * (1.0 - length(n) * 0.4)) + vec3(spec * 0.8);
    }

    vec2 b2 = vec2(sin(uTime * 2.6 + 1.2) * 0.38 * uAspect, -0.06 + cos(uTime * 2.0) * 0.16);
    float d2 = sdCircle(p, b2, 0.045);
    if (d2 < 0.0) {
        vec2 n = (p - b2) / 0.045;
        float spec = pow(max(0.0, dot(normalize(vec3(n, 0.7)), normalize(vec3(-0.4, 0.6, 0.7)))), 14.0);
        col = vec3(0.0, 0.85, 1.0) * (0.45 + 0.55 * (1.0 - length(n) * 0.4)) + vec3(spec * 0.9);
    }

    // 5. Crisp static HUD crosshair in center (proves Static HUD Guard locks UI!)
    float chX = step(abs(p.y), 0.003) * step(0.012, abs(p.x)) * step(abs(p.x), 0.036);
    float chY = step(abs(p.x), 0.003) * step(0.012, abs(p.y)) * step(abs(p.y), 0.036);
    float chRing = smoothstep(0.004, 0.001, abs(length(p) - 0.058));
    col = mix(col, vec3(0.95, 1.0, 0.98), clamp(chX + chY + chRing * 0.7, 0.0, 1.0));

    // 6. Interactive touch-response target dot (test zero-buffer lag with finger drag!)
    if (uTouchActive > 0.5) {
        vec2 tp = vec2((uTouchPos.x - 0.5) * uAspect, uTouchPos.y - 0.5);
        float td = sdCircle(p, tp, 0.042);
        col = mix(col, vec3(1.0, 0.92, 0.15), smoothstep(0.004, -0.004, td));
        col += vec3(1.0, 0.92, 0.15) * exp(-max(td, 0.0) * 55.0) * 0.55;
    }

    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""
}
