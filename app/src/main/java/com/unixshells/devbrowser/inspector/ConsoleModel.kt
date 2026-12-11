package com.unixshells.devbrowser.inspector

import org.json.JSONObject

enum class Level { VERBOSE, INFO, LOG, WARN, ERROR }
enum class MsgKind { LOG, COMMAND, RESULT, EXCEPTION, BROWSER }

data class ConsoleMsg(
    val id: Long,
    val level: Level,
    val kind: MsgKind,
    val args: List<RemoteObj>,
    val text: String,
    val url: String?,
    val line: Int,
    val column: Int,
    val stack: List<CallFrameRef>,
    val timestamp: Double,
    val depth: Int,
    var repeat: Int = 1,
)

/** Console messages for one tab: console.* calls, exceptions, browser log entries, evaluations. */
class ConsoleModel(private val session: InspectorSession) {
    companion object { const val LIMIT = 2000 }

    val messages = mutableListOf<ConsoleMsg>()
    val changed = Signal()
    var preserveLog = false
    private var nextId = 1L
    private var depth = 0

    val errorCount get() = messages.count { it.level == Level.ERROR }
    val warningCount get() = messages.count { it.level == Level.WARN }

    fun enable() {
        session.send("Runtime.enable")
        session.send("Log.enable")
    }

    fun clear() {
        messages.clear()
        depth = 0
        session.send("Runtime.discardConsoleEntries")
        changed.emit()
    }

    fun onNavigated() {
        if (!preserveLog) { messages.clear(); depth = 0; changed.emit() }
    }

    fun onEvent(method: String, p: JSONObject) {
        when (method) {
            "Runtime.consoleAPICalled" -> onConsoleApi(p)
            "Runtime.exceptionThrown" -> {
                val d = p.obj("exceptionDetails") ?: return
                val ex = d.obj("exception")?.let(RemoteObj::parse)
                val text = ex?.description?.lineSequence()?.firstOrNull() ?: d.optString("text")
                add(Level.ERROR, MsgKind.EXCEPTION, listOfNotNull(ex), "Uncaught " + text.removePrefix("Uncaught "),
                    d.str("url"), d.optInt("lineNumber"), d.optInt("columnNumber"), parseStack(d.obj("stackTrace")),
                    p.optDouble("timestamp"))
            }
            "Log.entryAdded" -> {
                val e = p.obj("entry") ?: return
                val level = when (e.optString("level")) {
                    "error" -> Level.ERROR; "warning" -> Level.WARN; "verbose" -> Level.VERBOSE; else -> Level.INFO
                }
                add(level, MsgKind.BROWSER, emptyList(), e.optString("text"), e.str("url"), e.optInt("lineNumber"), 0,
                    parseStack(e.obj("stackTrace")), e.optDouble("timestamp"))
            }
            "Runtime.executionContextsCleared" -> depth = 0
        }
    }

    private fun onConsoleApi(p: JSONObject) {
        val type = p.optString("type")
        val args = p.arr("args").objects().map(RemoteObj::parse)
        val stack = parseStack(p.obj("stackTrace"))
        val top = stack.firstOrNull()
        val level = when (type) {
            "error", "assert" -> Level.ERROR
            "warning" -> Level.WARN
            "debug" -> Level.VERBOSE
            "info" -> Level.INFO
            else -> Level.LOG
        }
        when (type) {
            "clear" -> { messages.clear(); depth = 0; changed.emit(); return }
            "endGroup" -> { depth = (depth - 1).coerceAtLeast(0); return }
        }
        val text = formatArgs(args).let { if (type == "assert") "Assertion failed: $it" else it }
        add(level, MsgKind.LOG, args, text, top?.url, top?.line ?: 0, top?.column ?: 0, stack, p.optDouble("timestamp"))
        if (type == "startGroup" || type == "startGroupCollapsed") depth++
    }

    fun addCommand(code: String) =
        add(Level.LOG, MsgKind.COMMAND, emptyList(), code, null, 0, 0, emptyList(), System.currentTimeMillis().toDouble())

    /** Runs [code] like the DevTools console and appends the command and its result. */
    fun execute(code: String) {
        addCommand(code)
        session.evaluate(code, forConsole = true) { value, error, exception ->
            when {
                error != null -> add(Level.ERROR, MsgKind.RESULT, emptyList(), error, null, 0, 0, emptyList(), 0.0)
                exception != null -> {
                    val ex = exception.obj("exception")?.let(RemoteObj::parse)
                    add(Level.ERROR, MsgKind.RESULT, listOfNotNull(ex),
                        "Uncaught " + (ex?.description?.lineSequence()?.firstOrNull() ?: exception.optString("text")),
                        null, 0, 0, parseStack(exception.obj("stackTrace")), 0.0)
                }
                value != null -> add(Level.LOG, MsgKind.RESULT, listOf(value), value.format(false), null, 0, 0, emptyList(), 0.0)
            }
        }
    }

    private fun add(level: Level, kind: MsgKind, args: List<RemoteObj>, text: String, url: String?, line: Int,
                    column: Int, stack: List<CallFrameRef>, ts: Double) {
        val last = messages.lastOrNull()
        if (last != null && kind == MsgKind.LOG && last.kind == MsgKind.LOG && last.text == text &&
            last.level == level && last.url == url && last.line == line && args.none { it.objectId != null }) {
            last.repeat++
        } else {
            messages += ConsoleMsg(nextId++, level, kind, args, text, url, line, column, stack, ts, depth)
            if (messages.size > LIMIT) messages.removeAt(0)
        }
        changed.emit()
    }

    /** Applies console format specifiers (%s %d %i %f %o %O %c) like the browser does. */
    fun formatArgs(args: List<RemoteObj>): String {
        if (args.isEmpty()) return ""
        val first = args[0]
        val rest = args.drop(1).toMutableList()
        val sb = StringBuilder()
        if (first.type == "string" && (first.value as? String)?.contains('%') == true) {
            val f = first.value as String
            var i = 0
            while (i < f.length) {
                val c = f[i]
                if (c == '%' && i + 1 < f.length) {
                    val spec = f[i + 1]
                    when (spec) {
                        's', 'd', 'i', 'f', 'o', 'O' -> {
                            val a = if (rest.isNotEmpty()) rest.removeAt(0) else null
                            sb.append(when {
                                a == null -> "%$spec"
                                spec == 'd' || spec == 'i' -> (a.value as? Number)?.toLong()?.toString() ?: "NaN"
                                spec == 'f' -> (a.value as? Number)?.toDouble()?.toString() ?: "NaN"
                                else -> a.format(top = true)
                            })
                            i += 2; continue
                        }
                        'c' -> { if (rest.isNotEmpty()) rest.removeAt(0); i += 2; continue }
                        '%' -> { sb.append('%'); i += 2; continue }
                    }
                }
                sb.append(c); i++
            }
        } else {
            sb.append(first.format(top = true))
        }
        rest.forEach { sb.append(' ').append(it.format(top = true)) }
        return sb.toString()
    }
}
