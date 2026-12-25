package app.tubehaus.desktop

import app.tubehaus.ui.pictureSample
import app.tubehaus.ui.squareCrop
import java.awt.Color
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * A person's picture from a file on the computer (#655): its middle square, at most [size] pixels a side, as a JPEG.
 * Throws when the file isn't a picture Java can read (JPEG, PNG, GIF, BMP).
 */
internal fun squareJpeg(file: File, size: Int): ByteArray = squareJpeg(readSmall(file, size), size)

/** [file] read a power of two smaller where it still has [size] pixels in its square, as on Android: a 50 MP photo isn't decoded whole */
private fun readSmall(file: File, size: Int): BufferedImage {
    val notPicture = { error("not a picture: ${file.name}") }
    return (ImageIO.createImageInputStream(file) ?: notPicture()).use { s ->
        val r = ImageIO.getImageReaders(s).asSequence().firstOrNull() ?: notPicture()
        try {
            r.setInput(s, true, true)
            val n = pictureSample(r.getWidth(0), r.getHeight(0), size)
            r.read(0, r.defaultReadParam.apply { setSourceSubsampling(n, n, 0, 0) })
        } finally {
            r.dispose()
        }
    }
}

internal fun squareJpeg(img: BufferedImage, size: Int): ByteArray {
    val (x, y, side) = squareCrop(img.width, img.height)
    val n = minOf(size, side)
    // area averaging: a big photo made small in one step stays smooth (bicubic alone leaves it grainy)
    val small = img.getSubimage(x, y, side, side).getScaledInstance(n, n, Image.SCALE_AREA_AVERAGING)
    // JPEG has no transparency: a PNG's see-through parts become white, not black
    val out = BufferedImage(n, n, BufferedImage.TYPE_INT_RGB)
    out.createGraphics().apply { color = Color.WHITE; fillRect(0, 0, n, n); drawImage(small, 0, 0, null); dispose() }
    return ByteArrayOutputStream().also { if (!ImageIO.write(out, "jpg", it)) error("no JPEG writer") }.toByteArray()
}
