package com.kruxsys.klex.ui.common

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter

/** A black-on-white QR code of [text], [size] px square (sign-in and "Link from phone"). */
fun qrBitmap(text: String, size: Int): Bitmap {
    val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    val bmp = createBitmap(size, size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            bmp[x, y] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
    }
    return bmp
}
