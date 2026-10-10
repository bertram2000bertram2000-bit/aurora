import com.aurora.agent.service.ApprovalNotice

/*
 * The approval notification's pure parts: one id per waiting request, two different button addresses, and text that stays short
 * however long the command is.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

fun main() {
    val a = ApprovalNotice.notificationId("chat1", "tool1")
    ok("the id is stable for the same request", a == ApprovalNotice.notificationId("chat1", "tool1"))
    ok("another tool gets another id", a != ApprovalNotice.notificationId("chat1", "tool2"))
    ok("another chat gets another id", a != ApprovalNotice.notificationId("chat2", "tool1"))
    ok("ids stay clear of the progress and question notifications", listOf("a" to "b", "", "x" to "toolu_01XYZ").isNotEmpty() && ApprovalNotice.notificationId("", "") >= ApprovalNotice.BASE_ID)
    ok("ids are never negative, whatever the hash", (1..2000).all { ApprovalNotice.notificationId("chat$it", "tool-${it * 7919}") >= ApprovalNotice.BASE_ID })
    ok("1 and 2 are not approval ids", !ApprovalNotice.isApprovalId(1) && !ApprovalNotice.isApprovalId(2) && ApprovalNotice.isApprovalId(a))

    val acc = ApprovalNotice.addressFor("c", "t", true)
    val den = ApprovalNotice.addressFor("c", "t", false)
    ok("accept and deny have different addresses", acc != den && acc.endsWith("/accept") && den.endsWith("/deny"), "$acc $den")
    ok("a different request has a different address", acc != ApprovalNotice.addressFor("c", "t2", true))
    ok("odd characters can't break the address", ApprovalNotice.addressFor("a b/c", "t?x#y", true).let { !it.drop("aurora-approval://".length).contains(' ') && !it.contains('#') && !it.contains('?') && it.count { ch -> ch == '/' } == 5 }, ApprovalNotice.addressFor("a b/c", "t?x#y", true))

    ok("headline is the first line", ApprovalNotice.headline("Run: ls\nmore") == "Run: ls")
    ok("a blank summary still says something", ApprovalNotice.headline("  ") == "A tool is waiting")
    ok("headline is clipped", ApprovalNotice.headline("x".repeat(500)).length == 100)

    val d = ApprovalNotice.detail("Phone: Wi-Fi off", listOf("Phone setting (Shizuku)", "Wi-Fi off"))
    ok("detail is the summary then the preview", d == "Phone: Wi-Fi off\nPhone setting (Shizuku)\nWi-Fi off", d)
    ok("blank preview lines are dropped", ApprovalNotice.detail("S", listOf("", "  ", "a")) == "S\na")
    ok("no preview is just the headline", ApprovalNotice.detail("S", emptyList()) == "S")
    val many = ApprovalNotice.detail("S", (1..20).map { "line $it" })
    ok("only the first lines show, with a count of the rest", many.lines().size == 8 && many.endsWith("… 14 more") && many.contains("line 6") && !many.contains("line 7"), many)
    val long = ApprovalNotice.detail("S", listOf("y".repeat(1000)))
    ok("a long line is clipped", long.lines()[1].length == 160, long.lines()[1].length)
    val total = ApprovalNotice.detail("S", (1..6).map { "z".repeat(150) })
    ok("the whole text stays short", total.length <= 710 && total.endsWith("…"), total.length)
    ok("carriage returns don't leak into the text", !ApprovalNotice.detail("S", listOf("a\rb")).contains('\r'))

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    if (failures > 0) System.exit(1)
}
