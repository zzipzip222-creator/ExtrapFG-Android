package com.extrapfg.app.engine

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * Real-time multi-scale OpenGL ES 3.0 GPU Frame Extrapolation pipeline.
 *
 * Key latency characteristic:
 *  - When a new real source frame arrives, Pass 0..3 execute once (ingest + 3-level
 *    luma/gradient pyramid + hierarchical optical flow + optional acceleration).
 *  - On intermediate vsync refreshes between source frames, ONLY Pass 4 runs (a single
 *    fullscreen extrapolation quad warp), minimizing GPU load, heat, and latency.
 *  - Never calls glFinish() or glReadPixels(); scene-cut detection runs 100% on GPU.
 */
class ExtrapolationGLPipeline {

    private class RenderTarget(val width: Int, val height: Int) {
        val fboId: Int
        val texId: Int

        init {
            val fbos = IntArray(1)
            val texs = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            fboId = fbos[0]
            texId = texs[0]

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA8,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                texId,
                0
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }

        fun release() {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(texId), 0)
        }
    }

    private var emptyVao: Int = 0
    private var oesTextureId: Int = 0

    private var progIngestOes = 0
    private var progIngest2D = 0
    private var progLumaGrad = 0
    private var progLumaDown = 0
    private var progMotionCoarse = 0
    private var progMotionRefine = 0
    private var progAccel = 0
    private var progExtrapolate = 0
    private var progDemo = 0

    // Cached uniform locations
    private var locOesTex = -1
    private var locOesMat = -1
    private var loc2dTex = -1
    private var locLumaTex = -1
    private var locLumaTexel = -1
    private var locDownTex = -1
    private var locDownTexel = -1
    private var locCoarseCurr = -1
    private var locCoarsePrev = -1
    private var locCoarsePrevMv = -1
    private var locCoarseTexel = -1
    private var locCoarseSearch = -1
    private var locCoarseHasPrev = -1
    private var locRefCurr = -1
    private var locRefPrev = -1
    private var locRefParentMv = -1
    private var locRefPrevMv = -1
    private var locRefTexel = -1
    private var locRefRadius = -1
    private var locRefHudGuard = -1
    private var locRefSubpixel = -1
    private var locRefHasPrev = -1
    private var locAccCurrMv = -1
    private var locAccPrevMv = -1
    private var locExtCurrCol = -1
    private var locExtPrevCol = -1
    private var locExtCurrL8 = -1
    private var locExtPrevL8 = -1
    private var locExtMv = -1
    private var locExtAccel = -1
    private var locExtOutTexel = -1
    private var locExtFlowTexel = -1
    private var locExtAlpha = -1
    private var locExtAccelDamp = -1
    private var locExtSplitPos = -1
    private var locExtUseQuad = -1
    private var locExtUseSharp = -1
    private var locExtSceneCut = -1
    private var locExtInterp = -1
    private var locExtDebug = -1
    private var locDemoTime = -1
    private var locDemoAspect = -1
    private var locDemoTouch = -1
    private var locDemoTouchActive = -1

    // Ping-pong GPU render targets
    private var demoTarget: RenderTarget? = null
    private var colorTargets = arrayOfNulls<RenderTarget>(2)
    private var lumaHalf = arrayOfNulls<RenderTarget>(2)
    private var lumaQuarter = arrayOfNulls<RenderTarget>(2)
    private var lumaEighth = arrayOfNulls<RenderTarget>(2)
    private var mvCoarse = arrayOfNulls<RenderTarget>(2)
    private var mvQuarter = arrayOfNulls<RenderTarget>(2)
    private var mvFine = arrayOfNulls<RenderTarget>(2)
    private var accelTarget: RenderTarget? = null

    private var currIdx = 0
    private var mvIdx = 0
    private var sourceFramesIngested = 0
    private var mvFramesComputed = 0

    private var surfaceWidth = 0
    private var surfaceHeight = 0
    var flowWidth = 0
        private set
    var flowHeight = 0
        private set
    private var activeFlowScale = -1f
    private var lastConfig: ExtrapolationConfig = ExtrapolationConfig()

    fun init() {
        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        emptyVao = vaos[0]

        val oes = IntArray(1)
        GLES30.glGenTextures(1, oes, 0)
        oesTextureId = oes[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        progIngestOes = buildProgramSafe(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.INGEST_OES_FRAGMENT,
            "IngestOES"
        )
        progIngest2D = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.INGEST_2D_FRAGMENT,
            "Ingest2D"
        )
        progLumaGrad = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.LUMA_GRAD_FRAGMENT,
            "LumaGrad"
        )
        progLumaDown = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.LUMA_DOWNSAMPLE_FRAGMENT,
            "LumaDown"
        )
        progMotionCoarse = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.MOTION_COARSE_FRAGMENT,
            "MotionCoarse"
        )
        progMotionRefine = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.MOTION_REFINE_FRAGMENT,
            "MotionRefine"
        )
        progAccel = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.ACCEL_FRAGMENT,
            "Accel"
        )
        progExtrapolate = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.EXTRAPOLATE_FRAGMENT,
            "Extrapolate"
        )
        progDemo = buildProgram(
            ExtrapolationShaders.FULLSCREEN_VERTEX,
            ExtrapolationShaders.DEMO_SCENE_FRAGMENT,
            "DemoScene"
        )

        cacheLocations()
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    fun getExternalTextureId(): Int = oesTextureId

    fun ensureTargets(outWidth: Int, outHeight: Int, flowResolutionScale: Float) {
        if (outWidth <= 0 || outHeight <= 0) return
        val clampedScale = flowResolutionScale.coerceIn(0.5f, 1.0f)
        if (outWidth == surfaceWidth &&
            outHeight == surfaceHeight &&
            clampedScale == activeFlowScale &&
            colorTargets[0] != null
        ) {
            return
        }

        releaseTargets()
        surfaceWidth = outWidth
        surfaceHeight = outHeight
        activeFlowScale = clampedScale

        // Keep internal color buffers capped at ~1080p for guaranteed low frame time
        val maxDim = 1280f
        val longEdge = max(outWidth, outHeight).toFloat()
        val colorCap = min(1f, maxDim / longEdge)
        val cw = max(160, (outWidth * colorCap).toInt() and 0xFFFE)
        val ch = max(160, (outHeight * colorCap).toInt() and 0xFFFE)

        val baseW = max(96, (cw * clampedScale).toInt() and 0xFFFE)
        val baseH = max(96, (ch * clampedScale).toInt() and 0xFFFE)
        val w2 = max(64, baseW / 2)
        val h2 = max(64, baseH / 2)
        val w4 = max(32, baseW / 4)
        val h4 = max(32, baseH / 4)
        val w8 = max(16, baseW / 8)
        val h8 = max(16, baseH / 8)

        flowWidth = w2
        flowHeight = h2

        demoTarget = RenderTarget(cw, ch)
        for (i in 0..1) {
            colorTargets[i] = RenderTarget(cw, ch)
            lumaHalf[i] = RenderTarget(w2, h2)
            lumaQuarter[i] = RenderTarget(w4, h4)
            lumaEighth[i] = RenderTarget(w8, h8)
            mvCoarse[i] = RenderTarget(w8, h8)
            mvQuarter[i] = RenderTarget(w4, h4)
            mvFine[i] = RenderTarget(w2, h2)
        }
        accelTarget = RenderTarget(w2, h2)

        currIdx = 0
        mvIdx = 0
        sourceFramesIngested = 0
        mvFramesComputed = 0
        Log.i(TAG, "Targets ready: color=${cw}x${ch}, flow=${w2}x${h2}/${w4}x${h4}/${w8}x${h8}")
    }

    /**
     * Renders a new synthetic demo frame into the offscreen buffer and ingests it
     * through the extrapolation motion-estimation pipeline.
     */
    fun onNewDemoSourceFrame(
        timeSec: Float,
        touchX: Float,
        touchY: Float,
        touchActive: Boolean,
        config: ExtrapolationConfig
    ) {
        val dt = demoTarget ?: return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dt.fboId)
        GLES30.glViewport(0, 0, dt.width, dt.height)
        GLES30.glUseProgram(progDemo)
        GLES30.glUniform1f(locDemoTime, timeSec)
        GLES30.glUniform1f(locDemoAspect, surfaceWidth.toFloat() / max(1, surfaceHeight).toFloat())
        GLES30.glUniform2f(locDemoTouch, touchX, 1f - touchY)
        GLES30.glUniform1f(locDemoTouchActive, if (touchActive) 1f else 0f)
        drawFullscreenTriangle()

        ingestInternal(useOes = false, texId = dt.texId, texMatrix = null, config = config)
    }

    /**
     * Zero-copy ingest of a new real frame arriving from SurfaceTexture (video or screen capture).
     */
    fun onNewOesSourceFrame(texMatrix: FloatArray, config: ExtrapolationConfig) {
        if (progIngestOes == 0) return
        ingestInternal(useOes = true, texId = oesTextureId, texMatrix = texMatrix, config = config)
    }

    private fun ingestInternal(
        useOes: Boolean,
        texId: Int,
        texMatrix: FloatArray?,
        config: ExtrapolationConfig
    ) {
        val prevIdx = currIdx
        currIdx = 1 - currIdx
        val currCol = colorTargets[currIdx] ?: return
        val lhCurr = lumaHalf[currIdx] ?: return
        val lqCurr = lumaQuarter[currIdx] ?: return
        val l8Curr = lumaEighth[currIdx] ?: return

        // Pass 0: Ingest color into currColor
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, currCol.fboId)
        GLES30.glViewport(0, 0, currCol.width, currCol.height)
        if (useOes && texMatrix != null) {
            GLES30.glUseProgram(progIngestOes)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES30.glUniform1i(locOesTex, 0)
            GLES30.glUniformMatrix4fv(locOesMat, 1, false, texMatrix, 0)
        } else {
            GLES30.glUseProgram(progIngest2D)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glUniform1i(loc2dTex, 0)
        }
        drawFullscreenTriangle()

        // Pass 0b: Luma + Gradient (1/2)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lhCurr.fboId)
        GLES30.glViewport(0, 0, lhCurr.width, lhCurr.height)
        GLES30.glUseProgram(progLumaGrad)
        bindTex2D(0, currCol.texId, locLumaTex)
        GLES30.glUniform2f(locLumaTexel, 1f / currCol.width, 1f / currCol.height)
        drawFullscreenTriangle()

        // Pass 0c: Downsample Luma (1/4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lqCurr.fboId)
        GLES30.glViewport(0, 0, lqCurr.width, lqCurr.height)
        GLES30.glUseProgram(progLumaDown)
        bindTex2D(0, lhCurr.texId, locDownTex)
        GLES30.glUniform2f(locDownTexel, 1f / lhCurr.width, 1f / lhCurr.height)
        drawFullscreenTriangle()

        // Pass 0d: Downsample Luma (1/8)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, l8Curr.fboId)
        GLES30.glViewport(0, 0, l8Curr.width, l8Curr.height)
        GLES30.glUseProgram(progLumaDown)
        bindTex2D(0, lqCurr.texId, locDownTex)
        GLES30.glUniform2f(locDownTexel, 1f / lqCurr.width, 1f / lqCurr.height)
        drawFullscreenTriangle()

        sourceFramesIngested++
        lastConfig = config

        // Need at least 2 real frames to compute motion vectors
        if (sourceFramesIngested < 2) return

        val lhPrev = lumaHalf[prevIdx] ?: return
        val lqPrev = lumaQuarter[prevIdx] ?: return
        val l8Prev = lumaEighth[prevIdx] ?: return

        val prevMvIdx = mvIdx
        mvIdx = 1 - mvIdx
        val hasPrevMv = if (mvFramesComputed > 0) 1 else 0

        val mcCurr = mvCoarse[mvIdx] ?: return
        val mcPrev = mvCoarse[prevMvIdx] ?: return
        val mqCurr = mvQuarter[mvIdx] ?: return
        val mqPrev = mvQuarter[prevMvIdx] ?: return
        val mfCurr = mvFine[mvIdx] ?: return
        val mfPrev = mvFine[prevMvIdx] ?: return
        val acc = accelTarget ?: return

        // Pass 1: Coarse motion estimation (1/8)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mcCurr.fboId)
        GLES30.glViewport(0, 0, mcCurr.width, mcCurr.height)
        GLES30.glUseProgram(progMotionCoarse)
        bindTex2D(0, l8Curr.texId, locCoarseCurr)
        bindTex2D(1, l8Prev.texId, locCoarsePrev)
        bindTex2D(2, mcPrev.texId, locCoarsePrevMv)
        GLES30.glUniform2f(locCoarseTexel, 1f / l8Curr.width, 1f / l8Curr.height)
        GLES30.glUniform1i(locCoarseSearch, config.searchScale.coerceIn(1, 3))
        GLES30.glUniform1i(locCoarseHasPrev, hasPrevMv)
        drawFullscreenTriangle()

        // Pass 2: Medium refinement (1/4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mqCurr.fboId)
        GLES30.glViewport(0, 0, mqCurr.width, mqCurr.height)
        GLES30.glUseProgram(progMotionRefine)
        bindTex2D(0, lqCurr.texId, locRefCurr)
        bindTex2D(1, lqPrev.texId, locRefPrev)
        bindTex2D(2, mcCurr.texId, locRefParentMv)
        bindTex2D(3, mqPrev.texId, locRefPrevMv)
        GLES30.glUniform2f(locRefTexel, 1f / lqCurr.width, 1f / lqCurr.height)
        GLES30.glUniform1f(locRefRadius, 1.5f)
        GLES30.glUniform1f(locRefHudGuard, config.hudGuardStrength)
        GLES30.glUniform1i(locRefSubpixel, if (config.quality.useFineLevel) 0 else 1)
        GLES30.glUniform1i(locRefHasPrev, hasPrevMv)
        drawFullscreenTriangle()

        val activeCurrMv: RenderTarget
        val activePrevMv: RenderTarget
        if (config.quality.useFineLevel) {
            // Pass 3: Fine refinement + sub-pixel Lucas-Kanade polish (1/2)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mfCurr.fboId)
            GLES30.glViewport(0, 0, mfCurr.width, mfCurr.height)
            GLES30.glUseProgram(progMotionRefine)
            bindTex2D(0, lhCurr.texId, locRefCurr)
            bindTex2D(1, lhPrev.texId, locRefPrev)
            bindTex2D(2, mqCurr.texId, locRefParentMv)
            bindTex2D(3, mfPrev.texId, locRefPrevMv)
            GLES30.glUniform2f(locRefTexel, 1f / lhCurr.width, 1f / lhCurr.height)
            GLES30.glUniform1f(locRefRadius, 1.25f)
            GLES30.glUniform1f(locRefHudGuard, config.hudGuardStrength)
            GLES30.glUniform1i(locRefSubpixel, 1)
            GLES30.glUniform1i(locRefHasPrev, hasPrevMv)
            drawFullscreenTriangle()
            activeCurrMv = mfCurr
            activePrevMv = mfPrev
        } else {
            activeCurrMv = mqCurr
            activePrevMv = mqPrev
        }

        // Pass 3b: Optional second-order acceleration field
        if (config.kinematic == KinematicModel.QUADRATIC_ACCEL && mvFramesComputed > 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, acc.fboId)
            GLES30.glViewport(0, 0, acc.width, acc.height)
            GLES30.glUseProgram(progAccel)
            bindTex2D(0, activeCurrMv.texId, locAccCurrMv)
            bindTex2D(1, activePrevMv.texId, locAccPrevMv)
            drawFullscreenTriangle()
        }

        mvFramesComputed++
    }

    /**
     * Pass 4: Renders the final zero-buffer extrapolated output straight to the EGL window surface.
     * Runs on every display vsync (~0.3 ms on mobile GPUs).
     */
    fun renderToScreen(
        alpha: Float,
        isInterpolation: Boolean,
        config: ExtrapolationConfig
    ) {
        val currCol = colorTargets[currIdx] ?: return
        val prevIdx = 1 - currIdx
        val prevCol = colorTargets[prevIdx] ?: currCol
        val l8Curr = lumaEighth[currIdx] ?: return
        val l8Prev = lumaEighth[prevIdx] ?: l8Curr
        val mvTex = if (config.quality.useFineLevel) {
            mvFine[mvIdx] ?: return
        } else {
            mvQuarter[mvIdx] ?: return
        }
        val acc = accelTarget ?: mvTex

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)

        if (sourceFramesIngested < 2 || !config.enabled) {
            // Immediate passthrough with 0 delay before 2nd frame arrives or when disabled
            GLES30.glUseProgram(progIngest2D)
            bindTex2D(0, currCol.texId, loc2dTex)
            drawFullscreenTriangle()
            return
        }

        GLES30.glUseProgram(progExtrapolate)
        bindTex2D(0, currCol.texId, locExtCurrCol)
        bindTex2D(1, prevCol.texId, locExtPrevCol)
        bindTex2D(2, l8Curr.texId, locExtCurrL8)
        bindTex2D(3, l8Prev.texId, locExtPrevL8)
        bindTex2D(4, mvTex.texId, locExtMv)
        bindTex2D(5, acc.texId, locExtAccel)

        GLES30.glUniform2f(locExtOutTexel, 1f / currCol.width, 1f / currCol.height)
        GLES30.glUniform2f(locExtFlowTexel, 1f / mvTex.width, 1f / mvTex.height)
        GLES30.glUniform1f(locExtAlpha, alpha)
        GLES30.glUniform1f(locExtAccelDamp, config.accelDamping)
        GLES30.glUniform1f(locExtSplitPos, config.splitPosition.coerceIn(0.05f, 0.95f))
        val useQuad = if (
            config.kinematic == KinematicModel.QUADRATIC_ACCEL &&
            mvFramesComputed > 1 &&
            !isInterpolation
        ) 1 else 0
        GLES30.glUniform1i(locExtUseQuad, useQuad)
        GLES30.glUniform1i(locExtUseSharp, if (config.quality.useSharpening) 1 else 0)
        GLES30.glUniform1i(locExtSceneCut, if (config.sceneCutGuard) 1 else 0)
        GLES30.glUniform1i(locExtInterp, if (isInterpolation) 1 else 0)
        GLES30.glUniform1i(locExtDebug, config.debugView.id)

        drawFullscreenTriangle()
    }

    private fun drawFullscreenTriangle() {
        GLES30.glBindVertexArray(emptyVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
    }

    private fun bindTex2D(unit: Int, texId: Int, uniformLoc: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(uniformLoc, unit)
    }

    private fun cacheLocations() {
        if (progIngestOes != 0) {
            locOesTex = GLES30.glGetUniformLocation(progIngestOes, "uTex")
            locOesMat = GLES30.glGetUniformLocation(progIngestOes, "uTexMatrix")
        }
        loc2dTex = GLES30.glGetUniformLocation(progIngest2D, "uTex")
        locLumaTex = GLES30.glGetUniformLocation(progLumaGrad, "uTex")
        locLumaTexel = GLES30.glGetUniformLocation(progLumaGrad, "uTexelSize")
        locDownTex = GLES30.glGetUniformLocation(progLumaDown, "uTex")
        locDownTexel = GLES30.glGetUniformLocation(progLumaDown, "uTexelSize")

        locCoarseCurr = GLES30.glGetUniformLocation(progMotionCoarse, "uCurrLuma")
        locCoarsePrev = GLES30.glGetUniformLocation(progMotionCoarse, "uPrevLuma")
        locCoarsePrevMv = GLES30.glGetUniformLocation(progMotionCoarse, "uPrevMv")
        locCoarseTexel = GLES30.glGetUniformLocation(progMotionCoarse, "uTexelSize")
        locCoarseSearch = GLES30.glGetUniformLocation(progMotionCoarse, "uSearchScale")
        locCoarseHasPrev = GLES30.glGetUniformLocation(progMotionCoarse, "uHasPrevMv")

        locRefCurr = GLES30.glGetUniformLocation(progMotionRefine, "uCurrLuma")
        locRefPrev = GLES30.glGetUniformLocation(progMotionRefine, "uPrevLuma")
        locRefParentMv = GLES30.glGetUniformLocation(progMotionRefine, "uParentMv")
        locRefPrevMv = GLES30.glGetUniformLocation(progMotionRefine, "uPrevMv")
        locRefTexel = GLES30.glGetUniformLocation(progMotionRefine, "uTexelSize")
        locRefRadius = GLES30.glGetUniformLocation(progMotionRefine, "uRadius")
        locRefHudGuard = GLES30.glGetUniformLocation(progMotionRefine, "uHudGuard")
        locRefSubpixel = GLES30.glGetUniformLocation(progMotionRefine, "uEnableSubpixel")
        locRefHasPrev = GLES30.glGetUniformLocation(progMotionRefine, "uHasPrevMv")

        locAccCurrMv = GLES30.glGetUniformLocation(progAccel, "uCurrMv")
        locAccPrevMv = GLES30.glGetUniformLocation(progAccel, "uPrevMv")

        locExtCurrCol = GLES30.glGetUniformLocation(progExtrapolate, "uCurrColor")
        locExtPrevCol = GLES30.glGetUniformLocation(progExtrapolate, "uPrevColor")
        locExtCurrL8 = GLES30.glGetUniformLocation(progExtrapolate, "uCurrLumaEighth")
        locExtPrevL8 = GLES30.glGetUniformLocation(progExtrapolate, "uPrevLumaEighth")
        locExtMv = GLES30.glGetUniformLocation(progExtrapolate, "uMvTex")
        locExtAccel = GLES30.glGetUniformLocation(progExtrapolate, "uAccelTex")
        locExtOutTexel = GLES30.glGetUniformLocation(progExtrapolate, "uOutputTexelSize")
        locExtFlowTexel = GLES30.glGetUniformLocation(progExtrapolate, "uFlowTexelSize")
        locExtAlpha = GLES30.glGetUniformLocation(progExtrapolate, "uAlpha")
        locExtAccelDamp = GLES30.glGetUniformLocation(progExtrapolate, "uAccelDamp")
        locExtSplitPos = GLES30.glGetUniformLocation(progExtrapolate, "uSplitPos")
        locExtUseQuad = GLES30.glGetUniformLocation(progExtrapolate, "uUseQuadratic")
        locExtUseSharp = GLES30.glGetUniformLocation(progExtrapolate, "uUseSharpen")
        locExtSceneCut = GLES30.glGetUniformLocation(progExtrapolate, "uSceneCutGuard")
        locExtInterp = GLES30.glGetUniformLocation(progExtrapolate, "uInterpMode")
        locExtDebug = GLES30.glGetUniformLocation(progExtrapolate, "uDebugView")

        locDemoTime = GLES30.glGetUniformLocation(progDemo, "uTime")
        locDemoAspect = GLES30.glGetUniformLocation(progDemo, "uAspect")
        locDemoTouch = GLES30.glGetUniformLocation(progDemo, "uTouchPos")
        locDemoTouchActive = GLES30.glGetUniformLocation(progDemo, "uTouchActive")
    }

    private fun releaseTargets() {
        demoTarget?.release()
        demoTarget = null
        accelTarget?.release()
        accelTarget = null
        for (i in 0..1) {
            colorTargets[i]?.release()
            colorTargets[i] = null
            lumaHalf[i]?.release()
            lumaHalf[i] = null
            lumaQuarter[i]?.release()
            lumaQuarter[i] = null
            lumaEighth[i]?.release()
            lumaEighth[i] = null
            mvCoarse[i]?.release()
            mvCoarse[i] = null
            mvQuarter[i]?.release()
            mvQuarter[i] = null
            mvFine[i]?.release()
            mvFine[i] = null
        }
    }

    fun release() {
        releaseTargets()
        val programs = intArrayOf(
            progIngestOes, progIngest2D, progLumaGrad, progLumaDown,
            progMotionCoarse, progMotionRefine, progAccel, progExtrapolate, progDemo
        )
        for (p in programs) {
            if (p != 0) GLES30.glDeleteProgram(p)
        }
        if (oesTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        if (emptyVao != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(emptyVao), 0)
            emptyVao = 0
        }
    }

    private fun buildProgramSafe(vsSrc: String, fsSrc: String, label: String): Int {
        return try {
            buildProgram(vsSrc, fsSrc, label)
        } catch (t: Throwable) {
            Log.w(TAG, "Optional shader $label unavailable: ${t.message}")
            0
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String, label: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc, "$label.VS")
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc, "$label.FS")
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw RuntimeException("Link failed [$label]: $log")
        }
        return program
    }

    private fun compileShader(type: Int, src: String, label: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw RuntimeException("Compile failed [$label]: $log")
        }
        return shader
    }

    companion object {
        private const val TAG = "ExtrapGLPipeline"
    }
}
