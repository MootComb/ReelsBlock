package io.github.sfsakhawat999.reelsblock.xposed

import android.content.Context
import android.net.Uri
import java.util.Collections

/**
 * Parses the uBlock-style cosmetic filter list from assets and builds
 * per-host CSS/JS injection payloads.
 *
 * Supported syntax:
 *   domain##selector              -> hide matching elements
 *   domain##selector:style(css)   -> append inline style to matching elements
 *   :has(...)                     -> native CSS :has (Chrome 105+, GeckoView)
 *   :has-text(...)                -> emulated in JS via textContent match
 *   :upward(...)                  -> emulated in JS by walking ancestors
 */
internal object CssFilterEngine {

    private const val ASSET_NAME = "css_filters.txt"

    /** host -> list of raw rule bodies (selector part after ##). */
    private var rulesByHost: Map<String, List<Rule>>? = null

    /** Parsed rule: selector + optional action (hide / style). */
    data class Rule(
        val selector: String,
        val style: String? = null,
    )

    /** Load rules from assets once. */
    private const val MODULE_PACKAGE = "io.github.sfsakhawat999.reelsblock"

    fun load(context: Context) {
        if (rulesByHost != null) return
        val moduleAssets = runCatching {
            context.createPackageContext(MODULE_PACKAGE, 0).assets
        }.getOrNull()
        if (moduleAssets == null) {
            Engine.log("ReelsBlock: css module context unavailable")
            return
        }
        val text = runCatching {
            moduleAssets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrElse {
            Engine.log("ReelsBlock: css filter asset open failed: " + it)
            null
        }
        if (text == null) {
            Engine.log("ReelsBlock: css filter asset missing")
            return
        }
        rulesByHost = parse(text)
        Engine.log("ReelsBlock: css filter loaded: " + (rulesByHost?.size ?: 0) + " hosts")
    }

    /** Lazy load: call on first access if the app context is already known. */
    private fun ensureLoaded() {
        if (rulesByHost != null) return
        val ctx = Engine.currentAppContext() ?: return
        load(ctx)
    }

    private fun parse(text: String): Map<String, List<Rule>> {
        val map = HashMap<String, MutableList<Rule>>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("!")) continue
            val sep = line.indexOf("##")
            if (sep <= 0) continue
            val domain = line.substring(0, sep).trim().lowercase()
            val body = line.substring(sep + 2).trim()
            if (body.isEmpty()) continue
            val style = extractStyleAction(body)
            val selector = if (style != null) body.substringBefore(":style(") else body
            map.getOrPut(domain) { ArrayList() }.add(Rule(selector, style))
        }
        return map.mapValues { it.value.toList() }
    }

    private fun extractStyleAction(body: String): String? {
        val open = body.lastIndexOf(":style(")
        if (open < 0) return null
        val close = body.lastIndexOf(")")
        if (close <= open) return null
        return body.substring(open + ":style(".length, close)
    }

    /** True if any rule exists for this host. */
    fun hasRulesFor(host: String): Boolean {
        ensureLoaded()
        val h = normalizeHost(host)
        val map = rulesByHost ?: return false
        return map[h] != null || map[stripSubdomain(h)] != null
    }

    /** Rules applicable to [host]. */
    fun rulesFor(host: String): List<Rule> {
        ensureLoaded()
        val h = normalizeHost(host)
        val map = rulesByHost ?: return emptyList()
        val out = ArrayList<Rule>()
        map[h]?.let { out.addAll(it) }
        map[stripSubdomain(h)]?.let { out.addAll(it) }
        return out
    }

    /**
     * Build a self-contained JS payload that:
     *  - injects a <style> tag with all plain selectors,
     *  - emulates :has-text(...) and :upward(...) via MutationObserver,
     *  - applies :style(...) actions.
     */
    fun buildJs(host: String): String? {
        ensureLoaded()
        val rules = rulesFor(host)
        if (rules.isEmpty()) return null

        val plainSelectors = ArrayList<String>()
        val hasTextRules = ArrayList<Pair<String, String>>() // selector without :has-text, text
        val upwardRules = ArrayList<Pair<String, String>>() // inner selector, ancestor selector

        for (r in rules) {
            var sel = r.selector
            if (sel.contains(":has-text(")) {
                val text = extractPseudoArg(sel, ":has-text(")
                val stripped = stripPseudo(sel, ":has-text(")
                if (text != null) hasTextRules.add(stripped to text)
            }
            if (sel.contains(":upward(")) {
                val anc = extractPseudoArg(sel, ":upward(")
                val stripped = stripPseudo(sel, ":upward(")
                if (anc != null) upwardRules.add(stripped to anc)
            }
            if (!sel.contains(":has-text(") && !sel.contains(":upward(") && r.style == null) {
                plainSelectors.add(sel)
            }
            if (r.style != null) {
                // style action is applied via JS below
                plainSelectors.add("$sel|style|${r.style}")
            }
        }

        val sb = StringBuilder()
        sb.append("(function(){")
        sb.append("try{")
        // 1. plain CSS
        if (plainSelectors.any { !it.contains("|style|") }) {
            sb.append("var css=")
            sb.append(jsString(plainSelectors.filter { !it.contains("|style|") }.joinToString(",") + "{display:none!important}"))
            sb.append(";")
            sb.append("var s=document.createElement('style');s.id='reelsblock-css';s.textContent=css;(document.head||document.documentElement).appendChild(s);")
        }
        // 2. style actions
        val styleRules = plainSelectors.filter { it.contains("|style|") }
        if (styleRules.isNotEmpty()) {
            sb.append("var styleRules=[")
            sb.append(styleRules.joinToString(",") { spec ->
                val parts = spec.split("|style|", limit = 2)
                "{" + "s:" + jsString(parts[0]) + ",c:" + jsString(parts.getOrElse(1) { "" }) + "}"
            })
            sb.append("];")
            sb.append("for(var i=0;i<styleRules.length;i++){var r=styleRules[i];var els=document.querySelectorAll(r.s);for(var j=0;j<els.length;j++){els[j].style.cssText+=';'+r.c;}}")
        }
        // 3. has-text + upward
        if (hasTextRules.isNotEmpty() || upwardRules.isNotEmpty()) {
            sb.append("var hasText=")
            sb.append("[" + hasTextRules.joinToString(",") { (sel, text) ->
                "{" + "s:" + jsString(sel) + ",t:" + jsString(text) + "}"
            } + "];")
            sb.append("var upward=")
            sb.append("[" + upwardRules.joinToString(",") { (inner, anc) ->
                "{" + "i:" + jsString(inner) + ",a:" + jsString(anc) + "}"
            } + "];")
            sb.append("function apply(){")
            sb.append("for(var i=0;i<hasText.length;i++){var r=hasText[i];var els=document.querySelectorAll(r.s);for(var j=0;j<els.length;j++){var e=els[j];if(e.textContent&&e.textContent.indexOf(r.t)>=0){e.style.display='none';}}}")
            sb.append("for(var i=0;i<upward.length;i++){var r=upward[i];var els=document.querySelectorAll(r.i);for(var j=0;j<els.length;j++){var p=els[j];while(p&&p!==document.body){if(p.matches&&p.matches(r.a)){p.style.display='none';break;}p=p.parentElement;}}}")
            sb.append("}")
            sb.append("apply();")
            sb.append("var mo=new MutationObserver(apply);mo.observe(document.documentElement,{childList:true,subtree:true});")
        }
        sb.append("}catch(e){}")
        sb.append("})();")
        return sb.toString()
    }

    private fun extractPseudoArg(sel: String, pseudo: String): String? {
        val i = sel.indexOf(pseudo)
        if (i < 0) return null
        val start = i + pseudo.length
        var depth = 1
        var end = start
        while (end < sel.length && depth > 0) {
            val c = sel[end]
            if (c == '(') depth++
            else if (c == ')') depth--
            end++
        }
        if (depth != 0) return null
        return sel.substring(start, end - 1)
    }

    private fun stripPseudo(sel: String, pseudo: String): String {
        val i = sel.indexOf(pseudo)
        if (i < 0) return sel
        val start = i + pseudo.length
        var depth = 1
        var end = start
        while (end < sel.length && depth > 0) {
            val c = sel[end]
            if (c == '(') depth++
            else if (c == ')') depth--
            end++
        }
        return sel.substring(0, i) + sel.substring(end)
    }

    private fun jsString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        sb.append("\"")
        return sb.toString()
    }

    private fun normalizeHost(host: String): String {
        val h = host.lowercase()
        return if (h.startsWith("www.")) h.substring(4) else h
    }

    private fun stripSubdomain(host: String): String {
        val parts = host.split(".")
        return if (parts.size >= 3) parts.subList(parts.size - 2, parts.size).joinToString(".") else host
    }

    /** Extract host from a URL string. */
    fun hostOf(url: String): String? = runCatching { Uri.parse(url).host }.getOrNull()
}
