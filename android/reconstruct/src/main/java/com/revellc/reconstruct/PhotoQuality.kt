package com.revellc.reconstruct

import android.graphics.BitmapFactory
import java.io.File
import kotlin.math.abs

// Downsampled luma and edge checks are local hints. Never re-encode the source.
fun photoWarning(file: File): Boolean {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, opts)
    opts.inJustDecodeBounds = false
    if (opts.outWidth < 1 || opts.outHeight < 1) return true
    opts.inSampleSize = 1
    while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 384) opts.inSampleSize *= 2
    val image = BitmapFactory.decodeFile(file.path, opts) ?: return true
    try {
        val row = IntArray(image.width)
        val above = IntArray(image.width)
        var total = 0L
        var edges = 0L
        for (y in 0 until image.height step 2) {
            image.getPixels(row, 0, row.size, 0, y, row.size, 1)
            var previous = 0
            row.forEachIndexed { x, c ->
                val l = ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
                total += l
                if (x > 0) edges += abs(l - previous)
                if (y > 0) edges += abs(l - above[x])
                above[x] = l
                previous = l
            }
        }
        val count = image.width * ((image.height + 1) / 2)
        return count < 1 || total / count !in 18..240 || edges / count < 4
    } finally {
        image.recycle()
    }
}
