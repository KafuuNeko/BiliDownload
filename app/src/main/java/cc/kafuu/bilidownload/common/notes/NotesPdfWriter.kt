package cc.kafuu.bilidownload.common.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.graphics.createBitmap
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * 逐页写出横版 A4 笔记。整本 PdfDocument 会持有所有页面的绘制资源，长视频的截图会挤占原生内存。
 *
 * - 只复用一张两倍分辨率的页面位图。JPEG 直接写入输出流，内存中只累积页号和对象偏移。
 * - 可见字形由 Android 绘制，另外按基线写入不可见文字，供阅读器搜索、复制字幕。
 * - 调用方在全部页面成功后调用 [finish] 写入索引，异常或取消时关闭并丢弃未完成的文件。
 */
internal class NotesPdfWriter(file: File) : Closeable {
    companion object {
        const val WIDTH = 842
        const val HEIGHT = 595
        private const val SCALE = 2
        private const val JPEG_QUALITY = 90
        private const val HEX = "0123456789ABCDEF"
    }

    private val bitmap = createBitmap(width = WIDTH * SCALE, height = HEIGHT * SCALE)
    val canvas = Canvas(bitmap).apply { scale(SCALE.toFloat(), SCALE.toFloat()) }
    private val text = StringBuilder()
    private val pages = mutableListOf<Int>()
    private val offsets = mutableListOf(0L)
    private val output = FileOutputStream(file)

    /** 页树的子节点数和引用要到结束时才能确定，预留对象号后回填。 */
    private val pageTree = reserveObject()
    private val font = reserveObject()

    /** 写入固定的文档头和供隐藏文字使用的简体中文预定义字体。 */
    fun start() {
        // 头部二进制注释防止传输工具按纯文本改写后续 JPEG 数据。
        output.write("%PDF-1.4\n%âãÏÓ\n".toByteArray(Charsets.ISO_8859_1))
        val descendant = reserveObject()
        writeObject(
            id = descendant,
            body = "<< /Type /Font /Subtype /CIDFontType0 /BaseFont /STSong-Light " +
                "/CIDSystemInfo << /Registry (Adobe) /Ordering (GB1) /Supplement 4 >> >>"
        )
        writeObject(
            id = font,
            body = "<< /Type /Font /Subtype /Type0 /BaseFont /STSong-Light /Encoding /UniGB-UCS2-H " +
                "/DescendantFonts [$descendant 0 R] >>"
        )
        bitmap.eraseColor(Color.WHITE)
    }

    /** 字符串只以 UTF-16BE 十六进制写入内容流，字幕中的括号和换行不能改变 PDF 指令。 */
    fun addText(content: String, left: Float, baseline: Float, size: Float) {
        val bottom = HEIGHT - baseline
        text.append("BT /F $size Tf 3 Tr $left $bottom Td <")
        for (char in content) {
            val code = char.code
            text.append(HEX[code shr 12])
            text.append(HEX[(code shr 8) and 15])
            text.append(HEX[(code shr 4) and 15])
            text.append(HEX[code and 15])
        }
        text.append("> Tj ET\n")
    }

    /** 页面图像使用间接长度，压缩前不需要缓存整张 JPEG 或预估输出字节数。 */
    fun finishPage() {
        val image = reserveObject()
        val length = reserveObject()
        beginObject(id = image)
        writeAscii(
            value = "<< /Type /XObject /Subtype /Image /Width ${bitmap.width} /Height ${bitmap.height} " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length $length 0 R >>\nstream\n"
        )
        val start = output.channel.position()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
            throw IOException("Cannot encode notes page")
        }
        val size = output.channel.position() - start
        writeAscii(value = "\nendstream\nendobj\n")
        writeObject(id = length, body = size.toString())

        // 内容指令全为 ASCII，字符数与流的实际字节数一致。
        val commands = "q $WIDTH 0 0 $HEIGHT 0 0 cm /Im Do Q\n$text"
        val content = reserveObject()
        writeObject(
            id = content,
            body = "<< /Length ${commands.length} >>\nstream\n${commands}endstream"
        )
        val page = reserveObject()
        writeObject(
            id = page,
            body = "<< /Type /Page /Parent $pageTree 0 R /MediaBox [0 0 $WIDTH $HEIGHT] " +
                "/Resources << /XObject << /Im $image 0 R >> /Font << /F $font 0 R >> >> " +
                "/Contents $content 0 R >>"
        )
        pages.add(page)
        text.clear()
        bitmap.eraseColor(Color.WHITE)
    }

    /** 写完最后一页后提交页树、目录和按对象号排列的交叉引用表。 */
    fun finish() {
        finishPage()
        val children = pages.joinToString(" ") { "$it 0 R" }
        writeObject(
            id = pageTree,
            body = "<< /Type /Pages /Count ${pages.size} /Kids [$children] >>"
        )
        val catalog = reserveObject()
        writeObject(id = catalog, body = "<< /Type /Catalog /Pages $pageTree 0 R >>")

        // 传统 xref 的每个偏移固定为十位十进制，禁止生成溢出或本地化的索引。
        val xref = output.channel.position()
        writeAscii(value = "xref\n0 ${offsets.size}\n0000000000 65535 f \n")
        for (id in 1 until offsets.size) {
            writeAscii(value = String.format(Locale.US, "%010d 00000 n \n", offsets[id]))
        }
        writeAscii(value = "trailer\n<< /Size ${offsets.size} /Root $catalog 0 R >>\nstartxref\n$xref\n%%EOF\n")
    }

    private fun reserveObject(): Int {
        offsets.add(0L)
        return offsets.lastIndex
    }

    private fun beginObject(id: Int) {
        val offset = output.channel.position()
        if (offset > 9_999_999_999L) throw IOException("PDF offset overflow")
        offsets[id] = offset
        writeAscii(value = "$id 0 obj\n")
    }

    private fun writeObject(id: Int, body: String) {
        beginObject(id = id)
        writeAscii(value = "$body\nendobj\n")
    }

    private fun writeAscii(value: String) {
        output.write(value.toByteArray(Charsets.US_ASCII))
    }

    /** 无论写入是否成功都释放画布底图及文件描述符。 */
    override fun close() {
        bitmap.recycle()
        output.close()
    }
}
