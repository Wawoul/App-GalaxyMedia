package com.galaxymedia.player

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import androidx.annotation.RequiresApi
import java.io.File

/**
 * Everything that only exists on Android 9 (API 28) and newer.
 *
 * The app supports Android 7.0+ and plenty of cheap TV boxes still ship 7.1. On those, even a bare
 * `x as? AnimatedImageDrawable` is fatal: the class does not exist, so the very first image the
 * player showed threw NoClassDefFoundError and took the whole app down. Keeping every reference to
 * these classes inside this object - which callers only touch behind an SDK_INT check - means an
 * older device never tries to load them.
 */
@RequiresApi(28)
internal object Api28 {
    /** Decodes any image, including animated GIF/WebP. */
    fun decode(file: File): Drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))

    fun start(drawable: Drawable?) { (drawable as? AnimatedImageDrawable)?.start() }

    fun stop(drawable: Drawable?) { (drawable as? AnimatedImageDrawable)?.stop() }
}
