/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

/**
 * AGSL (Android Graphics Shading Language) sources for the modern glass layer.
 *
 * Everything here is compiled by [android.graphics.RuntimeShader] on-device, so there is no
 * asset I/O and no shader string can drift away from its Kotlin binder. All shaders return
 * **premultiplied** alpha (the AGSL contract) and never rely on a radial gradient or a static
 * XML layer.
 *
 * Uniform names are part of the contract with [GlassShaderBinder] and
 * [GlassAuroraRenderer]; every declared uniform is read, because `RuntimeShader` throws when a
 * uniform is missing (including uniforms the compiler optimised away).
 */
object GlassShaders {

    /**
     * Full-bleed aurora / fluid background.
     *
     * Costs one full-screen pass with a handful of `sin`/`cos`/`exp` calls and no offscreen
     * buffers or texture lookups. Motion comes only from `time`; freezing `time` (and setting
     * `motion` to `0`) yields the exact same look as a static shader.
     *
     * Uniforms:
     * - `resolution` px, `time` seconds, `motion` 0..1, `dark` 0/1
     * - `baseTop`/`baseMid`/`baseBottom` rgb (alpha unused), `c0..c3` rgb + blob strength,
     *   `veil` rgb + strength, `grain` 0..1
     */
    val AURORA: String = """
        uniform float2 resolution;
        uniform float time;
        uniform float motion;
        uniform float dark;
        uniform float4 baseTop;
        uniform float4 baseMid;
        uniform float4 baseBottom;
        uniform float4 c0;
        uniform float4 c1;
        uniform float4 c2;
        uniform float4 c3;
        uniform float4 veil;
        uniform float grain;

        float hash21(float2 p) {
            float2 q = fract(p * float2(123.34, 456.21));
            q += dot(q, q + 45.32);
            return fract(q.x * q.y);
        }

        half4 main(float2 fragCoord) {
            float2 res = max(resolution, float2(1.0, 1.0));
            float2 uv = fragCoord / res;
            float aspect = res.x / res.y;
            float2 q = uv - float2(0.5, 0.5);
            q.x *= aspect;
            float t = time * motion;

            // Slow domain warp; becomes a fixed field when motion == 0.
            float2 warp = float2(
                sin(q.y * 3.1 + t * 0.21) * 0.10 + sin(q.x * 4.4 - t * 0.13) * 0.045,
                cos(q.x * 2.7 - t * 0.18) * 0.09 + sin(q.y * 5.0 + t * 0.11) * 0.04
            );
            float2 p = q + warp;

            // Four drifting colour fields (top-left cyan, top-right rose,
            // bottom-left violet, bottom-right teal) in aspect-corrected space.
            float2 p0 = float2(-0.44 * aspect - 0.035 * sin(t * 0.17), -0.44 + 0.035 * cos(t * 0.13));
            float2 p1 = float2( 0.44 * aspect + 0.040 * cos(t * 0.15), -0.34 + 0.030 * sin(t * 0.19));
            float2 p2 = float2(-0.40 * aspect + 0.030 * cos(t * 0.12),  0.40 + 0.035 * sin(t * 0.16));
            float2 p3 = float2( 0.43 * aspect - 0.040 * sin(t * 0.14),  0.42 + 0.030 * cos(t * 0.11));

            float2 d0 = p - p0;
            float2 d1 = p - p1;
            float2 d2 = p - p2;
            float2 d3 = p - p3;
            float b0 = exp(-dot(d0, d0) * 3.6);
            float b1 = exp(-dot(d1, d1) * 3.9);
            float b2 = exp(-dot(d2, d2) * 3.4);
            float b3 = exp(-dot(d3, d3) * 3.8);

            // Vertical base wash (top -> mid -> bottom).
            float g = smoothstep(0.0, 1.0, uv.y);
            float3 base = g < 0.5
                ? mix(baseTop.rgb, baseMid.rgb, smoothstep(0.0, 0.5, g))
                : mix(baseMid.rgb, baseBottom.rgb, smoothstep(0.5, 1.0, g));
            float3 col = base;

            // Layered liquid colour; each blob fades in from the base wash.
            col = mix(col, c0.rgb, clamp(c0.a * b0 * (0.75 + 0.25 * b0), 0.0, 0.92));
            col = mix(col, c1.rgb, clamp(c1.a * b1 * (0.75 + 0.25 * b1), 0.0, 0.92));
            col = mix(col, c2.rgb, clamp(c2.a * b2 * (0.75 + 0.25 * b2), 0.0, 0.92));
            col = mix(col, c3.rgb, clamp(c3.a * b3 * (0.75 + 0.25 * b3), 0.0, 0.92));

            // Slow luminous ribbon to suggest light flowing through the glass.
            float ribbonY = 0.56 + 0.16 * sin(uv.x * 2.7 + t * 0.23 + 0.6 * sin(uv.x * 5.1 - t * 0.17));
            float r1 = (uv.y - ribbonY) * 4.2;
            float r2 = (uv.y - (ribbonY + 0.12)) * 7.5;
            float ribbon = exp(-r1 * r1);
            float ribbon2 = exp(-r2 * r2);
            col = mix(col, veil.rgb, clamp(veil.a * (ribbon * 0.55 + ribbon2 * 0.25), 0.0, 0.55));

            // Soft light from above; much weaker in dark mode so cards stay calm.
            float topGlow = exp(-(uv.y * 2.3 + 0.2 * abs(uv.x - 0.5))) * 0.10;
            col += float3(1.0, 1.0, 1.0) * topGlow * (1.0 - dark * 0.78);

            // Vignette; in dark mode also lift the far corners with a cool haze.
            float2 vq = q * float2(1.0, 1.12);
            float vig = smoothstep(0.30, 1.10, length(vq));
            col = col * (1.0 - dark * 0.28 * vig);
            col += float3(0.03, 0.035, 0.05) * vig * dark;

            // Fine dither to hide banding in large, smooth gradients.
            float n = hash21(floor(fragCoord));
            col += (n - 0.5) * (1.0 + grain * 2.0) / 255.0;

            col = min(max(col, float3(0.0, 0.0, 0.0)), float3(1.0, 1.0, 1.0));
            return half4(col.x, col.y, col.z, 1.0);
        }
    """.trimIndent()

    /**
     * Rounded glass surface drawn directly through a [android.graphics.Paint] shader.
     *
     * The shape is an analytic per-corner rounded-box SDF (top-left/right/bottom-right/bottom-left
     * radii in px). The shader composes, in order:
     * 1. a vertical tint wash supplied by the theme tokens,
     * 2. two coloured internal glows (accent wash),
     * 3. a lensing band near the rim that bends the internal light field (refraction cue),
     * 4. a thin Fresnel rim, an inner caustic ring and a directional specular streak,
     * 5. a broad top-left sheen and fine static frost grain.
     *
     * There is no `time` uniform on purpose: a surface is static, so it costs nothing between
     * invalidations. Motion lives in the aurora behind it.
     *
     * Uniforms: `size`, `radii`, `tintTop`, `tintBottom`, `edge`, `accentA`, `accentB`, `sheen`,
     * `edgeWidth`, `bevel`, `grain`, `refraction`, `opacity`.
     */
    val SURFACE: String = """
        uniform float2 size;
        uniform float4 radii;
        uniform float4 tintTop;
        uniform float4 tintBottom;
        uniform float4 edge;
        uniform float4 accentA;
        uniform float4 accentB;
        uniform float4 sheen;
        uniform float edgeWidth;
        uniform float bevel;
        uniform float grain;
        uniform float refraction;
        uniform float opacity;

        float hash21(float2 p) {
            float2 q = fract(p * float2(123.34, 456.21));
            q += dot(q, q + 45.32);
            return fract(q.x * q.y);
        }

        // Signed distance to a rounded box with independent per-corner radii.
        // radii = (topLeft, topRight, bottomRight, bottomLeft) in pixels.
        float sdRoundBox(float2 p, float2 halfSize, float4 r) {
            float rad = p.x > 0.0
                ? (p.y > 0.0 ? r.z : r.y)
                : (p.y > 0.0 ? r.w : r.x);
            float2 q = abs(p) - halfSize + rad;
            return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0, 0.0))) - rad;
        }

        half4 main(float2 fragCoord) {
            float2 sz = max(size, float2(1.0, 1.0));
            float2 p = fragCoord - 0.5 * sz;
            float d = sdRoundBox(p, 0.5 * sz, radii);
            float aa = 0.8;
            float coverage = 1.0 - smoothstep(-aa, aa, d);
            if (coverage <= 0.001) {
                return half4(0.0, 0.0, 0.0, 0.0);
            }
            float din = max(-d, 0.0);
            float2 uv = fragCoord / sz;

            // Outward surface normal from the SDF gradient (1px finite differences).
            float2 grad = float2(
                sdRoundBox(p + float2(1.0, 0.0), 0.5 * sz, radii) - d,
                sdRoundBox(p + float2(0.0, 1.0), 0.5 * sz, radii) - d
            );
            float2 nrm = grad / max(length(grad), 0.0001);

            // 1) base tint wash
            float g = clamp(uv.y * 0.86 + (1.0 - uv.x) * 0.14, 0.0, 1.0);
            float3 col = mix(tintTop.rgb, tintBottom.rgb, g);
            float alpha = mix(tintTop.a, tintBottom.a, g);

            // 2) coloured inner bloom: keeps the glass from reading as a flat grey overlay
            float2 q1 = (uv - float2(0.08, 0.02)) * float2(1.0, 1.45);
            float2 q2 = (uv - float2(0.96, 0.98)) * float2(1.0, 1.25);
            float wa = exp(-dot(q1, q1) * 5.5) * accentA.a;
            float wb = exp(-dot(q2, q2) * 5.0) * accentB.a;
            float wsum = wa + wb;
            if (wsum > 0.0001) {
                float3 accentCol = (accentA.rgb * wa + accentB.rgb * wb) / wsum;
                float mask = clamp(wsum, 0.0, 0.94);
                col = mix(col, accentCol, mask);
                alpha = mix(alpha, max(alpha, 0.55), mask * 0.35);
            }

            // 3) lensing band: pulls the internal light field toward the rim to suggest thickness
            float band = exp(-din / max(bevel, 1.0));
            float2 lens = p + nrm * band * bevel * 0.55 * refraction;
            float lg = clamp((lens.y + 0.5 * sz.y) / sz.y, 0.0, 1.0);
            float3 bent = mix(tintTop.rgb, tintBottom.rgb, lg);
            bent = mix(bent, col, 0.45);
            float3 rimLight = float3(1.0, 1.0, 1.0);
            float side = clamp(dot(nrm, float2(-0.58, -0.81)), -1.0, 1.0);
            float lensMix = clamp(band * 0.55 * refraction, 0.0, 0.85);
            col = mix(col, bent * 1.12 + rimLight * (0.05 + 0.07 * max(side, 0.0)), lensMix);
            // subtle chromatic split along the lens edge
            col += band * refraction * side * float3(0.035, 0.012, -0.02);

            // 4) Fresnel rim + inner caustic ring + directional specular
            float rimThin = exp(-din / max(edgeWidth * 1.35, 0.6));
            float innerRing = exp(-abs(d + bevel * 0.30) / max(bevel * 0.26, 1.0));
            float dirLight = clamp(dot(nrm, float2(-0.55, -0.83)), 0.0, 1.0);
            float specDir = clamp(dot(nrm, float2(-0.42, -0.91)), 0.0, 1.0);
            float specular = specDir * specDir;
            specular = specular * specular * specular;
            float edgeMask = clamp(
                rimThin * (0.30 + 0.70 * dirLight) + innerRing * 0.26 * (0.25 + 0.75 * dirLight),
                0.0, 1.0
            );
            float edgeA = clamp(edge.a * edgeMask, 0.0, 1.0);
            col = mix(col, edge.rgb, edgeA);
            alpha = max(alpha, edgeA * 0.92);

            // 5) broad top-left sheen + crisp specular streak hugging the lit rim
            float2 s1 = (uv - float2(0.26, 0.04)) * float2(1.7, 3.0);
            float sweep = exp(-dot(s1, s1) * 2.4);
            float streak = specular * exp(-din / max(bevel * 0.65, 1.0));
            float sheenAmount = clamp(sheen.a * (sweep * 0.26 + streak * 0.65), 0.0, 0.85);
            col = mix(col, sheen.rgb, sheenAmount);
            alpha = clamp(alpha + sheenAmount * 0.12, 0.0, 1.0);

            // 6) static frost grain in screen space (no time term => no shimmer)
            float n1 = hash21(floor(fragCoord)) - 0.5;
            float n2 = hash21(floor(fragCoord * 0.5) + 19.0) - 0.5;
            col += (n1 * 0.7 + n2 * 0.3) * 0.035 * grain;
            alpha = clamp(alpha + n1 * 0.02 * grain, 0.0, 1.0);

            float a = clamp(alpha, 0.0, 1.0) * opacity * coverage;
            col = min(max(col, float3(0.0, 0.0, 0.0)), float3(1.0, 1.0, 1.0));
            return half4(col.x * a, col.y * a, col.z * a, a);
        }
    """.trimIndent()

    /**
     * Content refraction shader for `RenderEffect.createRuntimeShaderEffect(shader, "content")`.
     *
     * The platform binds the rendered content of the node into the `content` shader uniform; we
     * bend that sampling near the rim, wash it with the glass tint, then draw the Fresnel rim,
     * sheen and grain on top. Pixels outside the rounded shape return the original content
     * untouched. Outside the shape the effect is a no-op, so it is safe on a node whose bounds
     * are larger than the visible glass (e.g. a full-width hero with inset content).
     *
     * Use [GlassEffectFactory.frostedContentEffect] to chain this after a blur (outer = glass,
     * inner = blur => `glass(blur(content))`).
     *
     * Uniforms: `content`, plus the same set as [SURFACE] (minus the standalone shape draw).
     */
    val CONTENT_REFRACTION: String = """
        uniform shader content;
        uniform float2 size;
        uniform float4 radii;
        uniform float4 tintTop;
        uniform float4 tintBottom;
        uniform float4 edge;
        uniform float4 accentA;
        uniform float4 accentB;
        uniform float4 sheen;
        uniform float edgeWidth;
        uniform float bevel;
        uniform float grain;
        uniform float refraction;
        uniform float opacity;

        float hash21(float2 p) {
            float2 q = fract(p * float2(123.34, 456.21));
            q += dot(q, q + 45.32);
            return fract(q.x * q.y);
        }

        float sdRoundBox(float2 p, float2 halfSize, float4 r) {
            float rad = p.x > 0.0
                ? (p.y > 0.0 ? r.z : r.y)
                : (p.y > 0.0 ? r.w : r.x);
            float2 q = abs(p) - halfSize + rad;
            return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0, 0.0))) - rad;
        }

        half4 main(float2 fragCoord) {
            float2 sz = max(size, float2(1.0, 1.0));
            float2 p = fragCoord - 0.5 * sz;
            float d = sdRoundBox(p, 0.5 * sz, radii);
            float coverage = 1.0 - smoothstep(-1.2, 1.2, d);
            half4 src = content.eval(fragCoord);
            if (coverage <= 0.001) {
                return src;
            }
            float3 srcRgb = float3(src.rgb);
            float srcA = float(src.a);
            float din = max(-d, 0.0);
            float2 uv = fragCoord / sz;

            float2 grad = float2(
                sdRoundBox(p + float2(1.0, 0.0), 0.5 * sz, radii) - d,
                sdRoundBox(p + float2(0.0, 1.0), 0.5 * sz, radii) - d
            );
            float2 nrm = grad / max(length(grad), 0.0001);

            // Refract the node's own rendered content near the rim.
            float band = exp(-din / max(bevel, 1.0));
            float2 bend = nrm * band * bevel * 0.22 * refraction;
            half4 refracted = content.eval(fragCoord + bend);
            float3 refractedRgb = float3(refracted.rgb);
            float refractedA = float(refracted.a);

            float g = clamp(uv.y * 0.86 + (1.0 - uv.x) * 0.14, 0.0, 1.0);
            float3 tint = mix(tintTop.rgb, tintBottom.rgb, g);
            float tintA = clamp(mix(tintTop.a, tintBottom.a, g) * opacity, 0.0, 1.0);

            // Translucent wash over (premultiplied) content.
            float3 col = refractedRgb * (1.0 - tintA) + tint * tintA * coverage;
            float a = refractedA * (1.0 - tintA) + tintA * coverage;

            // Coloured inner bloom belongs to the glass, so composite it over the result.
            float2 q1 = (uv - float2(0.08, 0.02)) * float2(1.0, 1.45);
            float2 q2 = (uv - float2(0.96, 0.98)) * float2(1.0, 1.25);
            float wa = exp(-dot(q1, q1) * 5.5) * accentA.a;
            float wb = exp(-dot(q2, q2) * 5.0) * accentB.a;
            float wsum = wa + wb;
            if (wsum > 0.0001) {
                float3 accentCol = (accentA.rgb * wa + accentB.rgb * wb) / wsum;
                float mask = clamp(wsum, 0.0, 0.90);
                col = mix(col, accentCol * coverage, mask * 0.60);
                a = mix(a, max(a, 0.60 * coverage), mask * 0.30);
            }

            // Fresnel rim and inner ring on top of the content.
            float rimThin = exp(-din / max(edgeWidth * 1.35, 0.6));
            float innerRing = exp(-abs(d + bevel * 0.30) / max(bevel * 0.26, 1.0));
            float dirLight = clamp(dot(nrm, float2(-0.55, -0.83)), 0.0, 1.0);
            float edgeMask = clamp(
                rimThin * (0.30 + 0.70 * dirLight) + innerRing * 0.22,
                0.0, 1.0
            );
            float edgeA = clamp(edge.a * edgeMask, 0.0, 1.0);
            col = mix(col, edge.rgb * coverage, edgeA);
            a = max(a, edgeA * coverage);

            // Broad sheen + static frost grain.
            float2 s1 = (uv - float2(0.26, 0.04)) * float2(1.7, 3.0);
            float sweep = exp(-dot(s1, s1) * 2.4);
            float sheenAmount = clamp(sheen.a * sweep * 0.22, 0.0, 0.75);
            col = mix(col, sheen.rgb * coverage, sheenAmount);
            float n1 = hash21(floor(fragCoord)) - 0.5;
            col += n1 * 0.03 * grain * coverage;

            a = clamp(a, 0.0, 1.0);
            col = min(max(col, float3(0.0, 0.0, 0.0)), float3(1.0, 1.0, 1.0));

            // Preserve the original content outside the rounded glass shape.
            float3 outRgb = mix(srcRgb, col, coverage);
            float outA = mix(srcA, a, coverage);
            return half4(outRgb.x, outRgb.y, outRgb.z, outA);
        }
    """.trimIndent()
}
