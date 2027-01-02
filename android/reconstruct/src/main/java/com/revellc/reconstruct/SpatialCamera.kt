package com.revellc.reconstruct

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import com.google.ar.core.*
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

data class SpatialFrame(
    val mode: String,
    val triangles: FloatArray,
    val points: FloatArray,
    val camera: FloatArray,
    val tracking: Boolean,
    val intrinsics: FloatArray = floatArrayOf(),
    val timestamp: Long = 0,
    val originId: String = "",
    val displayCamera: FloatArray = camera,
)

class SpatialCamera(
    context: Context,
    private val onFrame: (SpatialFrame) -> Unit,
    private val onPhoto: (ByteArray, SpatialFrame) -> Unit,
    private val fallback: () -> Unit,
) : GLSurfaceView(context), GLSurfaceView.Renderer {
    private val session = run {
        System.loadLibrary("reconstruct")
        Session(context)
    }
    private val depth = session.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)
    private val mode = if (depth) "depth" else "sparse"
    private val shutter = AtomicBoolean()
    private var anchor: Anchor? = null
    private var stamp = 0L
    private var last = 0L
    private var program = 0
    private var texture = 0
    private var failed = false
    private val originId = java.util.UUID.randomUUID().toString()
    @Volatile private var active = false
    @Volatile private var closed = false
    private val vertices =
        floats().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            rewind()
        }
    private val uv = floats()

    private fun floats() =
        ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()

    init {
        try {
            session.configure(
                Config(session).apply {
                    if (depth) depthMode = Config.DepthMode.RAW_DEPTH_ONLY
                    focusMode = Config.FocusMode.AUTO
                }
            )
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            setRenderer(this)
        } catch (e: Exception) {
            session.close()
            throw e
        }
    }

    fun capture() {
        if (active) shutter.set(true)
    }

    override fun onResume() {
        if (active || closed) return
        session.resume()
        active = true
        super.onResume()
    }

    override fun onPause() {
        if (!active) return
        active = false
        shutter.set(false)
        super.onPause()
        session.pause()
    }

    fun close() {
        onPause()
        if (closed) return
        closed = true
        anchor?.detach()
        session.close()
    }

    private external fun mesh(
        depth: ByteBuffer,
        confidence: ByteBuffer,
        width: Int,
        height: Int,
        row: Int,
        pixel: Int,
        cr: Int,
        cp: Int,
        intrinsics: FloatArray,
        pose: FloatArray,
    ): FloatArray

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        texture = ids[0]
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        session.setCameraTextureName(texture)
        program = glCreateProgram()
        fun attach(type: Int, source: String) {
            val shader = glCreateShader(type)
            glShaderSource(shader, source)
            glCompileShader(shader)
            glAttachShader(program, shader)
            glDeleteShader(shader)
        }
        attach(
            GL_VERTEX_SHADER,
            "attribute vec2 p,t; varying vec2 uv; void main(){uv=t;gl_Position=vec4(p,0.,1.);}",
        )
        attach(
            GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES camera; varying vec2 uv; void main(){gl_FragColor=texture2D(camera,uv);}",
        )
        glLinkProgram(program)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        glViewport(0, 0, w, h)
        session.setDisplayGeometry(display?.rotation ?: 0, w, h)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (failed || !active) return
        try {
            val frame = session.update()
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                vertices,
                Coordinates2d.TEXTURE_NORMALIZED,
                uv,
            )
            glUseProgram(program)
            for ((key, buffer) in listOf("p" to vertices, "t" to uv)) {
                val location = glGetAttribLocation(program, key)
                buffer.rewind()
                glVertexAttribPointer(location, 2, GL_FLOAT, false, 0, buffer)
                glEnableVertexAttribArray(location)
            }
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            if (!shutter.get() && frame.timestamp - last < 200_000_000L) return
            last = frame.timestamp
            val camera = frame.camera
            if (camera.trackingState == TrackingState.TRACKING && anchor == null)
                anchor = session.createAnchor(camera.pose)
            val ref = anchor
            // A stopped anchor cannot recover. Never combine unrelated coordinates.
            if (ref?.trackingState == TrackingState.STOPPED) {
                failed = true
                post { if (!closed) fallback() }
                return
            }
            if (
                camera.trackingState != TrackingState.TRACKING ||
                    ref == null ||
                    ref.trackingState != TrackingState.TRACKING
            ) {
                shutter.set(false)
                post {
                    if (active)
                        onFrame(
                            SpatialFrame(
                                mode,
                                floatArrayOf(),
                                floatArrayOf(),
                                floatArrayOf(),
                                false,
                            )
                        )
                }
                return
            }
            val origin = ref.pose.inverse()
            val pose = origin.compose(camera.pose)
            val matrix = FloatArray(16).also { pose.toMatrix(it, 0) }
            var triangles = floatArrayOf()
            var points = floatArrayOf()
            if (depth) {
                try {
                    frame.acquireRawDepthImage16Bits().use { d ->
                        if (d.timestamp != stamp)
                            frame.acquireRawDepthConfidenceImage().use { c ->
                                require(
                                    d.width == c.width &&
                                        d.height == c.height &&
                                        d.timestamp == c.timestamp
                                )
                                val lens = camera.imageIntrinsics
                                val x = d.width.toFloat() / lens.imageDimensions[0]
                                val y = d.height.toFloat() / lens.imageDimensions[1]
                                val k =
                                    floatArrayOf(
                                        lens.focalLength[0] * x,
                                        lens.focalLength[1] * y,
                                        lens.principalPoint[0] * x,
                                        lens.principalPoint[1] * y,
                                    )
                                val a = d.planes.first()
                                val b = c.planes.first()
                                triangles =
                                    mesh(
                                        a.buffer,
                                        b.buffer,
                                        d.width,
                                        d.height,
                                        a.rowStride,
                                        a.pixelStride,
                                        b.rowStride,
                                        b.pixelStride,
                                        k,
                                        matrix,
                                    )
                                stamp = d.timestamp
                            }
                    }
                } catch (_: NotYetAvailableException) {
                    /* a photograph can still be taken */
                }
            } else
                frame.acquirePointCloud().use { cloud ->
                    val values = cloud.points
                    val list = ArrayList<Float>()
                    while (values.remaining() >= 4) {
                        val p = FloatArray(3).also { values.get(it) }
                        if (values.get() >= 0.5f) origin.transformPoint(p).forEach { list.add(it) }
                    }
                    points = list.toFloatArray()
                }
            val lens = camera.imageIntrinsics
            val sample =
                SpatialFrame(
                    mode,
                    triangles,
                    points,
                    matrix,
                    true,
                    lens.focalLength + lens.principalPoint,
                    frame.timestamp,
                    originId,
                    FloatArray(16).also {
                        origin.compose(camera.displayOrientedPose).toMatrix(it, 0)
                    },
                )
            post { if (active) onFrame(sample) }
            if (shutter.get())
                frame.acquireCameraImage().use {
                    val jpeg = encode(it)
                    if (shutter.getAndSet(false)) post { if (!closed) onPhoto(jpeg, sample) }
                }
        } catch (_: NotYetAvailableException) {
            // Wait for the next image.
        } catch (_: Exception) {
            failed = true
            post { if (!closed) fallback() }
        }
    }

    private fun encode(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val pixels = ByteArray(w * h * 3 / 2)
        image.planes.forEachIndexed { index, plane ->
            val buffer = plane.buffer
            val step = if (index == 0) 1 else 2
            val start = if (index == 0) 0 else w * h + 2 - index
            for (y in 0 until h / step) for (x in 0 until w / step) pixels[
                start + y * w + x * step] = buffer.get(y * plane.rowStride + x * plane.pixelStride)
        }
        val result = ByteArrayOutputStream()
        check(
            YuvImage(pixels, ImageFormat.NV21, w, h, null)
                .compressToJpeg(Rect(0, 0, w, h), 98, result)
        )
        return result.toByteArray()
    }

    companion object {
        fun available(context: Context): Boolean =
            try {
                if (
                    ArCoreApk.getInstance().checkAvailability(context) !=
                        ArCoreApk.Availability.SUPPORTED_INSTALLED
                )
                    false
                else {
                    System.loadLibrary("reconstruct")
                    true
                }
            } catch (_: LinkageError) {
                false
            } catch (_: Exception) {
                false
            }
    }
}
