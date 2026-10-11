package com.aurora.agent.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/**
 * A coordinate grid on the pictures of a background screen the model gets: thin lines every [GridMath.step] pixels of the
 * real screen, labelled with those real pixel numbers along the top and left edges. A model reads positions off a picture
 * badly, and worse when the picture is scaled down; with the grid it reads "the button is just right of x=600, below y=1400"
 * and taps there, in the screen's own coordinates, whatever size the picture arrived at. The live view in the chat stays
 * clean: only the model's copy gets the grid.
 */
object ShotGrid {
    fun draw(jpeg: ByteArray, screenW: Int, screenH: Int): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        if (bmp !== src) src.recycle()
        try {
            val scale = bmp.width.toFloat() / screenW.coerceAtLeast(1)
            val step = GridMath.step(screenW, screenH)
            val c = Canvas(bmp)
            val line = Paint().apply { color = Color.argb(110, 255, 0, 200); strokeWidth = maxOf(1f, bmp.width / 900f) }
            val major = Paint().apply { color = Color.argb(170, 255, 0, 200); strokeWidth = maxOf(1.5f, bmp.width / 600f) }
            val textSize = maxOf(11f, bmp.width / 48f)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; this.textSize = textSize; isFakeBoldText = true }
            val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; this.textSize = textSize; isFakeBoldText = true
                style = Paint.Style.STROKE; strokeWidth = textSize / 4
            }
            for (x in GridMath.lines(screenW, step)) {
                val px = x * scale
                c.drawLine(px, 0f, px, bmp.height.toFloat(), if (x % (step * 5) == 0) major else line)
                c.drawText("$x", px + 3, textSize + 2, halo)
                c.drawText("$x", px + 3, textSize + 2, text)
            }
            for (y in GridMath.lines(screenH, step)) {
                val py = y * scale
                c.drawLine(0f, py, bmp.width.toFloat(), py, if (y % (step * 5) == 0) major else line)
                c.drawText("$y", 3f, py - 3, halo)
                c.drawText("$y", 3f, py - 3, text)
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            return out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }
}
