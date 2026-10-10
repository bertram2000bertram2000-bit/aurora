import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.Modality
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.Role
import com.aurora.agent.provider.Entry
import com.aurora.agent.provider.Part
import com.aurora.agent.provider.acceptsPdf
import com.aurora.agent.provider.toEntries

/*
 * What a model is sent for each attached file (toEntries): a file the model reads natively goes as it is, and anything else is
 * named in a line that points to read_attachment, so no model is sent a file it can't use without a way to open it.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun att(name: String, kind: AttachmentKind, size: Long = 2_000_000) =
    Attachment("id-$name", "file:///x/$name", name, "application/octet-stream", size, kind)

private fun userParts(attachments: List<Attachment>, text: String = "please look", withTools: Boolean = true, pdfInput: Boolean = true, imageInput: Boolean = true): List<Part> {
    val history = listOf(ChatMessage("m1", Role.USER, text = text, attachments = attachments))
    val entries = toEntries(history, "k", withTools = withTools, imageInput = imageInput, pdfInput = pdfInput)
    return (entries.single() as Entry.User).parts
}

fun main() {
    val zip = userParts(listOf(att("bundle.zip", AttachmentKind.OTHER)))
    ok("zip: a note and the text, in that order", zip.size == 2 && zip[0] is Part.Text && zip[1] == Part.Text("please look"), zip.toString())
    val note = (zip[0] as Part.Text).text
    ok("zip: the note names the file and the tool", note.contains("Call read_attachment with name \"bundle.zip\""), note)
    ok("zip: the note gives the size", note.contains("1.9 MB"), note)
    ok("zip: no file is sent to the model", zip.none { it is Part.File })

    val pdfNoPdf = userParts(listOf(att("report.pdf", AttachmentKind.PDF)), pdfInput = false)
    ok("pdf on a model without PDF input: a note, not a file", pdfNoPdf[0] is Part.Text && (pdfNoPdf[0] as Part.Text).text.contains("read_attachment"), pdfNoPdf.toString())
    val pdfNative = userParts(listOf(att("report.pdf", AttachmentKind.PDF)), pdfInput = true)
    ok("pdf on a model with PDF input: sent as the file", pdfNative[0] is Part.File, pdfNative.toString())

    val photo = userParts(listOf(att("photo.jpg", AttachmentKind.IMAGE)), pdfInput = false)
    ok("pictures are always sent as files", photo[0] is Part.File)
    val text = userParts(listOf(att("notes.md", AttachmentKind.TEXT)), pdfInput = false)
    ok("text is always sent as a file (the provider inlines it)", text[0] is Part.File)

    val noTools = userParts(listOf(att("bundle.zip", AttachmentKind.OTHER)), withTools = false)
    ok("no tools: the note says the contents are unavailable", (noTools[0] as Part.Text).text.contains("tools are off"), noTools.toString())

    val multi = userParts(listOf(att("a.zip", AttachmentKind.OTHER), att("b.png", AttachmentKind.IMAGE)))
    ok("several files keep their order and the text comes last", multi.size == 3 && multi[0] is Part.Text && multi[1] is Part.File && multi[2] == Part.Text("please look"))

    val model = ModelInfo(id = "m", name = "m", providerId = "x", inputs = setOf(Modality.TEXT, Modality.IMAGE))
    ok("acceptsPdf: a model without PDF input says no", !acceptsPdf(model))
    ok("acceptsPdf: unknown capabilities say yes", acceptsPdf(ModelInfo(id = "m", name = "m", providerId = "x", inputs = null)))

    println(if (failures > 0) "\n$failures FAILED" else "ALL PASSED")
    if (failures > 0) System.exit(1)
}
