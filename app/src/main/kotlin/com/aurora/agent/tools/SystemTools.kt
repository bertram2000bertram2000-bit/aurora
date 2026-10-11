package com.aurora.agent.tools

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import com.aurora.agent.data.Settings
import com.aurora.agent.data.SystemRecoveryRecord
import com.aurora.agent.data.SystemRecoveryStore
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.newId
import com.aurora.agent.safety.ExecSafety
import com.aurora.agent.service.SystemAccess
import com.aurora.agent.service.TermuxRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** System operations use their own privilege identity, journal and undo route in every chat. */
class SystemTools(
    private val context: Context,
    val recovery: SystemRecoveryStore,
    private val settings: () -> Settings,
) : ToolRuntime {
    private val changes = Mutex()
    private val safety by lazy { ExecSafety(context) }
    override val specs = listOf(
        ToolSpec("device_capabilities", "Report actual access: Android app inventory, shared storage, Termux, " +
            "and Shizuku's running/permission/UID state. Check this before claiming device-wide access. " +
            "ADB shell is not root and cannot read other apps' private data.", schema(required = emptyList())),
        ToolSpec("device_apps", "List installed apps using Android's PackageManager with full package visibility, " +
            "not a Termux shell's filtered view. Reports total, matched and returned counts. Scope is Aurora's " +
            "current Android profile; other profiles/users are not included. System packages included by default.",
            schema("query" to prop("string", "Optional name or package substring."),
                "include_system" to prop("boolean", "Include system packages. Default true."),
                "launchable_only" to prop("boolean", "Only apps with a launcher entry. Default false."),
                "limit" to prop("integer", "Maximum entries (default 500, max 2000). Counts always describe the full query."),
                required = emptyList())),
        ToolSpec("run_system_command", "Run Android /system/bin/sh through Shizuku as ADB shell or root, " +
            "with the UID explicitly reported. Use pm, cmd, dumpsys, am, input, settings, logcat and toybox for " +
            "device operations. Use run_command for Termux Python, git and build tools. No sandbox around " +
            "system commands. Supply undo_command when you can restore the original state; it is saved before " +
            "execution and offered on the Undo card, even on failure. This is a best-effort compensating command, " +
            "not a filesystem snapshot. Without one, the approval preview explicitly says no automatic undo. " +
            "Stop/timeouts kill the ordinary process group; deliberately detached processes may escape it.",
            schema("command" to prop("string", "Android shell command. Do not prefix with adb shell."),
                "cwd" to prop("string", "Existing absolute folder. Default / (not Termux home)."),
                "undo_command" to prop("string", "Optional command restoring the previous state. Read/capture it first. " +
                    "Never invent a rollback or use a placeholder to avoid approval."),
                "run_in_background" to prop("boolean", "Return a job id and keep working."),
                "timeout_seconds" to prop("integer", "Time limit from command settings, up to the user's maximum."),
                "acknowledge" to ExecSafety.ackProp(),
                "reason" to prop("string", "With acknowledge: why this risky command is needed. The user sees it on the approval card."),
                required = listOf("command"))),
        ToolSpec("system_setting", "Read or change one Android system/secure/global setting through Shizuku. " +
            "Changes capture the exact previous value/absence, Android user and UID before writing and get " +
            "durable undo. Prefer this over raw settings commands. Undo refuses to overwrite a later change.",
            schema("action" to prop("string", "get, put, or delete. Default get."),
                "namespace" to prop("string", "system, secure, or global."),
                "key" to prop("string", "Setting name."), "value" to prop("string", "Value for put."),
                required = listOf("namespace", "key"))),
        ToolSpec("system_screenshot", "Capture the current phone screen through Shizuku and return an image " +
            "for visual inspection. Requires approval because it may include other apps' private information. " +
            "Protected screens may be blank. Capturing does not change the phone.", schema(required = emptyList())),
        ToolSpec("system_recovery", "List durable system-command recovery records, or restore one by id. " +
            "Interrupted commands may have partially changed the phone. Raw undo commands are best effort; " +
            "they cannot recover data that was never backed up. Records also appear in Settings → Device access.",
            schema("action" to prop("string", "list or restore. Default list."),
                "id" to prop("string", "Recovery id to restore."), required = emptyList())),
    )
    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? {
        val a = args(call)
        return when (call.name) {
            "system_screenshot" -> GateDecision(Gate.ASK)
            "system_setting" -> if (a.optString("action", "get") == "get") GateDecision(Gate.ALLOW)
                else GateDecision(gateFor(ToolKind.EXEC, mode))
            "system_recovery" -> if (a.optString("action", "list") == "list") GateDecision(Gate.ALLOW)
                else GateDecision(if (mode == PermissionMode.READ_ONLY) Gate.BLOCK else Gate.ASK)
            "run_system_command" -> {
                val hasUndo = a.optString("undo_command").isNotBlank()
                val guard = safety.gateSystem(a.optString("command"), "/", safety.opts(a), hasUndo, mode)
                if (guard != null && guard.gate == Gate.BLOCK) guard
                else if (guard != null && guard.gate == Gate.ALLOW) guard // refused with a coded notice when it executes
                else GateDecision(when {
                    mode == PermissionMode.READ_ONLY -> Gate.BLOCK
                    guard != null -> Gate.ASK
                    !hasUndo -> Gate.ASK
                    else -> gateFor(ToolKind.EXEC, mode)
                })
            }
            else -> null
        }
    }
    override suspend fun precheck(call: ModelEvent.ToolCall): String? {
        if (call.name != "run_system_command") return null
        val a = args(call)
        val command = a.optString("command")
        if (command.isBlank()) return null
        return safety.precheckSystem(command, a.optString("cwd").ifBlank { "/" }, safety.opts(a), a.optString("undo_command").isNotBlank())
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String = when (call.name) {
        "device_apps" -> "Listing installed apps"
        "device_capabilities" -> "Checking device access"
        "system_screenshot" -> "Capturing phone screen"
        "run_system_command" -> "Android $ " + args(call).optString("command").lineSequence().firstOrNull().orEmpty().take(70)
        "system_setting" -> "Android setting: " + args(call).optString("key")
        else -> "System recovery"
    }
    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val a = args(call)
        val out = arrayListOf(DiffLine(DiffLine.Kind.GAP, SystemAccess.status().label))
        when (call.name) {
            "run_system_command" -> {
                out += a.optString("command").lines().map { DiffLine(DiffLine.Kind.ADD, it) }
                val undo = a.optString("undo_command").takeIf { it.isNotBlank() }
                out += safety.previewLines(a.optString("command"), a.optString("cwd").ifBlank { "/" }, safety.opts(a), checkpoints = false, hasUndo = undo != null)
                if (undo != null) out += DiffLine(DiffLine.Kind.GAP, "Undo command (best effort, saved before execution):")
                undo?.lines()?.forEach { out += DiffLine(DiffLine.Kind.REMOVE, it) }
            }
            "system_screenshot" -> out += DiffLine(DiffLine.Kind.GAP, "Read the visible phone screen and send it to the chat model.")
            "system_setting" -> out += DiffLine(DiffLine.Kind.GAP, "Save the previous value before ${a.optString("action", "get")}: " +
                a.optString("namespace") + "/" + a.optString("key"))
            "system_recovery" -> {
                val r = withContext(Dispatchers.IO) { recovery.get(a.optString("id")) }
                out += DiffLine(DiffLine.Kind.GAP, "Restore ${r?.id ?: a.optString("id")}")
                r?.undoCommand?.lines()?.forEach { out += DiffLine(DiffLine.Kind.ADD, it) }
            }
        }
        return out
    }
    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = try {
        val a = args(call)
        when (call.name) {
            "device_capabilities" -> capabilities()
            "device_apps" -> withContext(Dispatchers.IO) { apps(a) }
            "run_system_command" -> changes.withLock {
                val command = need(a, "command")
                // Defense in depth: the gate already decided, but nothing forbidden or unacknowledged may reach Shizuku.
                safety.checkSystem(command, a.optString("cwd").ifBlank { "/" }, safety.opts(a), a.optString("undo_command").isNotBlank())
                val timeout = timeoutFor(call.name, call.args, settings(), a.optBoolean("run_in_background"))
                val r = SystemRecoveryRecord(UNDO_PREFIX + newId(), command,
                    a.optString("cwd").takeIf { it.isNotBlank() } ?: "/",
                    a.optString("undo_command").takeIf { it.isNotBlank() }, requireUid())
                runRecorded(r, timeout)
            }
            "system_setting" -> changes.withLock { setting(a) }
            "system_screenshot" -> screenshot()
            "system_recovery" -> when (a.optString("action", "list")) {
                "list" -> history()
                "restore" -> ToolResult(output = undo(need(a, "id")), summary = "Restored system change")
                else -> throw ToolError("action must be list or restore.")
            }
            else -> throw ToolError("Unknown system tool.")
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { ToolResult("Error: ${e.message ?: e.javaClass.simpleName}", true, "System operation failed") }

    private fun capabilities(): ToolResult {
        val s = SystemAccess.status()
        val json = JSONObject().put("app_inventory", "Full package visibility within Aurora's Android profile")
            .put("all_files_access", DirectFiles.granted()).put("termux_installed", TermuxRunner.isInstalled(context))
            .put("system_backend", s.label).put("shizuku_running", s.running).put("shizuku_permission", s.permitted)
            .put("system_uid", s.uid ?: JSONObject.NULL)
            .put("limits", "Shared-storage permission does not grant other apps' private data. " +
                "ADB shell is not root; Android/SELinux restrictions still apply. Raw commands do not have universal undo.")
        return ToolResult(json.toString(2), summary = s.label)
    }
    @Suppress("DEPRECATION")
    private fun apps(a: JSONObject): ToolResult {
        val pm = context.packageManager
        val all = pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
        val query = a.optString("query").trim()
        val matching = all.map { it to pm.getApplicationLabel(it).toString() }.filter { (app, name) ->
            (a.optBoolean("include_system", true) || app.flags and ApplicationInfo.FLAG_SYSTEM == 0) &&
                (!a.optBoolean("launchable_only", false) || pm.getLaunchIntentForPackage(app.packageName) != null) &&
                (query.isBlank() || name.contains(query, true) || app.packageName.contains(query, true))
        }.sortedBy { it.second.lowercase() }
        val shown = matching.take(a.optInt("limit", 500).coerceIn(1, 2000))
        val text = buildString {
            append("Android PackageManager · Aurora's current profile\n")
            append("Total installed packages: ${all.size}; matched: ${matching.size}; returned: ${shown.size}\n")
            append("System packages are not the same as launcher apps. Other Android profiles are outside this inventory.\n\n")
            shown.forEach { (app, name) -> append("$name | ${app.packageName} | " +
                (if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0) "system" else "user") +
                (if (!app.enabled) " | disabled" else "") + "\n") }
            if (shown.size < matching.size) append("\nOutput limited; increase limit or filter query. Do not describe returned count as total installed apps.")
        }
        return ToolResult(text.trim(), summary = "${matching.size} matching apps · ${all.size} packages total")
    }
    private fun requireUid(): Int {
        val s = SystemAccess.status()
        if (!s.permitted || s.uid == null) throw ToolError(s.label + ". Connect it in Settings → Device access.")
        return s.uid
    }
    private suspend fun raw(command: String): JSONObject = SystemAccess.run(context, newId(), command, "/", 20)
    private fun checkedOutput(r: JSONObject): String {
        if (r.has("error")) throw ToolError(r.getString("error"))
        if (r.optInt("exit_code", -1) != 0 || r.optBoolean("timed_out") || r.optBoolean("cancelled"))
            throw ToolError(r.optString("stderr").ifBlank { "Android command failed: ${r.optInt("exit_code", -1)}" })
        if (r.optBoolean("truncated")) throw ToolError("Android output was truncated; no change made.")
        return r.optString("stdout")
    }
    private suspend fun runRecorded(r: SystemRecoveryRecord, timeout: Int): ToolResult {
        withContext(Dispatchers.IO) { recovery.put(r) } // if saving fails, never start the command
        val result: JSONObject
        try {
            result = SystemAccess.run(context, r.id, r.command, r.cwd, timeout)
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { recovery.put(r.copy(state = "interrupted")) }
            throw e
        }
        val failed = result.has("error") || result.optInt("exit_code", -1) != 0 ||
            result.optBoolean("timed_out") || result.optBoolean("cancelled")
        withContext(Dispatchers.IO) { recovery.put(r.copy(state = if (failed) "failed" else "completed",
            exitCode = if (result.has("exit_code")) result.getInt("exit_code") else null)) }
        val message = buildString {
            append("Shizuku UID ${r.uid}; recovery id ${r.id}\n")
            append(result.toString(2))
            append(if (r.undoCommand != null) "\nUndo available: saved compensating command (best effort)."
                else "\nNo automatic undo for this raw command.")
            if (failed) append("\nA failed command may still have partially changed the phone; inspect before retrying.")
        }
        return ToolResult(message, failed, if (failed) "Android command failed" else "Android command completed",
            undoId = if (r.undoCommand != null) r.id else null)
    }
    private suspend fun setting(a: JSONObject): ToolResult {
        val action = a.optString("action", "get")
        val ns = need(a, "namespace")
        if (ns !in setOf("system", "secure", "global")) throw ToolError("Invalid settings namespace.")
        val key = need(a, "key")
        if (!key.matches(Regex("[A-Za-z0-9_.:-]+"))) throw ToolError("Invalid setting name.")
        val uid = requireUid()
        val user = checkedOutput(raw("am get-current-user")).trim().toIntOrNull()
            ?: throw ToolError("Couldn't determine the Android user.")
        val base = "settings --user $user"
        val get = "$base get $ns ${quote(key)}"
        if (action == "get") return ToolResult(checkedOutput(raw(get)), summary = "$ns/$key")
        if (action !in setOf("put", "delete")) throw ToolError("action must be get, put or delete.")
        val lines = checkedOutput(raw("$base list $ns")).lineSequence()
        val existed = lines.any { it.startsWith("$key=") }
        // settings get preserves newlines inside a value; list is used only to distinguish absence.
        val previous = if (existed) checkedOutput(raw(get)).removeSuffix("\n") else null
        val value = if (action == "put") need(a, "value", allowEmpty = true) else null
        val command = if (value == null) "$base delete $ns ${quote(key)}" else "$base put $ns ${quote(key)} ${quote(value)}"
        val undo = if (previous == null) "$base delete $ns ${quote(key)}" else "$base put $ns ${quote(key)} ${quote(previous)}"
        val r = SystemRecoveryRecord(UNDO_PREFIX + newId(), command, "/", undo, uid,
            verifyCommand = get, expectedOutput = (value ?: "null") + "\n")
        return runRecorded(r, settings().commandTimeoutSec)
    }
    override suspend fun undo(undoId: String): String = changes.withLock {
        val r = withContext(Dispatchers.IO) { recovery.get(undoId) } ?: throw ToolError("Recovery record is missing.")
        if (r.state == "restored") throw ToolError("This change was already restored.")
        val undo = r.undoCommand ?: throw ToolError("This command has no automatic undo; inspect its record first.")
        if (requireUid() != r.uid) throw ToolError("The backend UID changed. Restart Shizuku with the original access before restoring.")
        if (r.verifyCommand != null) {
            val current = checkedOutput(raw(r.verifyCommand))
            if (current != r.expectedOutput) throw ToolError("The setting differs from this change's result. Inspect it first; undo won't overwrite a later change.")
        }
        val response = SystemAccess.run(context, newId(), undo, r.cwd, settings().commandTimeoutSec)
        checkedOutput(response)
        withContext(Dispatchers.IO) { recovery.put(r.copy(state = "restored")) }
        "Restored ${r.id}. Raw command rollback is best effort; verify the result."
    }
    private suspend fun history(): ToolResult {
        val records = withContext(Dispatchers.IO) { recovery.list() }
        val text = records.take(100).joinToString("\n\n") {
            "${it.id} | ${it.state} | UID ${it.uid} | undo ${if (it.undoCommand == null) "unavailable" else "available"}\n${it.command.take(500)}"
        }.ifBlank { "No system recovery records yet." }
        return ToolResult(text, summary = "${records.size} recovery records")
    }
    private suspend fun screenshot(): ToolResult {
        val id = newId()
        val bytes = SystemAccess.screenshot(context, id)
        val f = withContext(Dispatchers.IO) {
            val dir = File(context.filesDir, "tool-images").apply { mkdirs() }
            File(dir, "phone-$id.jpg").apply { writeBytes(bytes) }
        }
        val attachment = Attachment(newId(), Uri.fromFile(f).toString(), f.name, "image/jpeg", f.length(), AttachmentKind.IMAGE)
        return ToolResult("Current phone screen. Inspect before acting; protected content may be blank.",
            summary = "Phone screenshot", images = listOf(attachment))
    }
    private fun args(call: ModelEvent.ToolCall) = JSONObject(call.args.ifBlank { "{}" })
    private fun need(a: JSONObject, key: String, allowEmpty: Boolean = false): String {
        if (!a.has(key) || a.isNull(key)) throw ToolError("$key is required.")
        val text = a.getString(key)
        if (!allowEmpty && text.isBlank()) throw ToolError("$key is empty.")
        if (text.contains('\u0000')) throw ToolError("$key contains NUL.")
        return text
    }
    companion object {
        const val UNDO_PREFIX = "system-"
        internal fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
    }
}
