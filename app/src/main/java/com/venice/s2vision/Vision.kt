package com.venice.s2vision

import android.content.Context
import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.dnn.Dnn
import org.opencv.dnn.Net
import org.opencv.imgproc.Imgproc
import java.io.File

object Vision {

    data class Box(val l: Float, val t: Float, val r: Float, val b: Float, val score: Float = 1f) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
    }

    private var net: Net? = null
    fun isReady(): Boolean = net != null

    fun init(ctx: Context) {
        if (net != null) return
        runCatching {
            val f = File(ctx.cacheDir, "yolov8n.onnx")
            if (!f.exists()) ctx.assets.open("yolov8n.onnx").use { i ->
                f.outputStream().use { o -> i.copyTo(o) }
            }
            net = Dnn.readNetFromONNX(f.absolutePath)
        }
    }

    private fun iou(a: Box, b: Box): Float {
        val x1 = maxOf(a.l, b.l); val y1 = maxOf(a.t, b.t)
        val x2 = minOf(a.r, b.r); val y2 = minOf(a.b, b.b)
        val w = maxOf(0f, x2 - x1); val h = maxOf(0f, y2 - y1)
        val inter = w * h
        val ua = (a.r - a.l) * (a.b - a.t) + (b.r - b.l) * (b.b - b.t) - inter
        return if (ua <= 0f) 0f else inter / ua
    }

    @Synchronized
    fun detectPersons(bmp: Bitmap): List<Box> {
        val n = net ?: return emptyList()
        val raw = ArrayList<Box>()
        val rgba = Mat(); val rgb = Mat(); val small = Mat()
        var blob: Mat? = null
        var fwd: Mat? = null
        try {
            Utils.bitmapToMat(bmp, rgba)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.resize(rgb, small, Size(640.0, 640.0))
            blob = Dnn.blobFromImage(small, 1.0 / 255.0, Size(640.0, 640.0), Scalar(0.0, 0.0, 0.0))
            n.setInput(blob!!)
            fwd = n.forward("")
            val sx = bmp.width / 640f
            val sy = bmp.height / 640f
            val r = fwd!!.rows(); val c = fwd.cols()
            val conf = 0.25f
            if (r < c) {
                for (i in 0 until c) {
                    val sc = fwd.get(4, i)[0].toFloat()
                    if (sc > conf) {
                        val cx = fwd.get(0, i)[0].toFloat() * sx
                        val cy = fwd.get(1, i)[0].toFloat() * sy
                        val w = fwd.get(2, i)[0].toFloat() * sx
                        val h = fwd.get(3, i)[0].toFloat() * sy
                        raw.add(Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, sc))
                    }
                }
            } else {
                for (i in 0 until r) {
                    val sc = fwd.get(i, 4)[0].toFloat()
                    if (sc > conf) {
                        val cx = fwd.get(i, 0)[0].toFloat() * sx
                        val cy = fwd.get(i, 1)[0].toFloat() * sy
                        val w = fwd.get(i, 2)[0].toFloat() * sx
                        val h = fwd.get(i, 3)[0].toFloat() * sy
                        raw.add(Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, sc))
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { rgba.release(); rgb.release(); small.release(); blob?.release(); fwd?.release() }
        }
        if (raw.isEmpty()) return emptyList()
        raw.sortByDescending { it.score }
        val out = ArrayList<Box>()
        for (b in raw) {
            if (out.none { iou(it, b) > 0.45f }) out.add(b)
        }
        return out
    }

    private val rgba = Mat(); private val hsv = Mat(); private val mask = Mat()
    private val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))

    @Synchronized
    fun detect(bmp: Bitmap, minArea: Double, hMin: Int, hMax: Int, sMin: Int, vMin: Int): List<Box> {
        Utils.bitmapToMat(bmp, rgba)
        Imgproc.cvtColor(rgba, hsv, Imgproc.COLOR_RGB2HSV)
        val m1 = Mat(); val m2 = Mat()
        Core.inRange(hsv, Scalar(hMin.toDouble(), sMin.toDouble(), vMin.toDouble()), Scalar(hMax.toDouble(), 255.0, 255.0), m1)
        Core.inRange(hsv, Scalar(170.0, sMin.toDouble(), vMin.toDouble()), Scalar(180.0, 255.0, 255.0), m2)
        Core.bitwise_or(m1, m2, mask)
        m1.release(); m2.release()
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, kernel)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        val out = ArrayList<Box>()
        for (c in contours) {
            val r = Imgproc.boundingRect(c)
            if (r.area() >= minArea) out.add(Box(r.x.toFloat(), r.y.toFloat(), (r.x + r.width).toFloat(), (r.y + r.height).toFloat()))
            c.release()
        }
        return out
    }
}
