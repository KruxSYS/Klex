package com.kruxsys.klex.link

import com.kruxsys.klex.link.LinkHttp.htmlEscape

/**
 * The phone page of the "Link from phone" flow: one self-contained HTML document (no external
 * resources), in the KruxSYS colours. Pure, so its escaping is tested.
 */
object LinkPage {

    private const val STYLE = """
body{margin:0;background:#0c1016;color:#e8ecf2;font:16px/1.45 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;
min-height:100vh;min-height:100dvh;display:flex;align-items:center;justify-content:center}
main{box-sizing:border-box;width:100%;max-width:440px;padding:24px 20px}
h1{font-size:22px;margin:0 0 4px}.by{color:#8e9bb0;font-size:13px;margin:0 0 20px}
p{color:#c9d1dd}label{display:block;margin:16px 0 6px;color:#c9d1dd}
input[type=text],input[type=url],input[type=email],input[type=password]{box-sizing:border-box;width:100%;padding:12px;
background:#111620;color:#e8ecf2;border:1px solid #2a3442;border-radius:2px;font-size:16px}
input:focus{outline:2px solid #22d3ee;border-color:#22d3ee}
fieldset{border:1px solid #2a3442;border-radius:2px;margin:16px 0 0;padding:8px 12px}
fieldset label{display:flex;gap:8px;align-items:center;margin:8px 0;color:#e8ecf2}
.hint{color:#8e9bb0;font-size:13px;margin-top:4px}
button{margin-top:24px;width:100%;padding:14px;background:#22d3ee;color:#031014;border:0;border-radius:2px;font-size:16px;font-weight:600}
.err{background:#2a0716;color:#ff8a80;border:1px solid #ff8a80;border-radius:2px;padding:10px 12px}
.ok{color:#6fdc95;font-size:18px}
"""

    /** Shows only the fields of the picked method; without JavaScript every field shows with its "for …" note. */
    private const val SCRIPT = """
function sync(){var m=document.querySelector('input[name=method]:checked');m=m?m.value:'';
document.querySelectorAll('[data-methods]').forEach(function(e){var l=e.getAttribute('data-methods').split(' ');
e.style.display=(l.indexOf(m)>=0)?'':'none';});}
document.querySelectorAll('input[name=method]').forEach(function(r){r.addEventListener('change',sync);});sync();
"""

    private fun page(title: String, body: String, script: Boolean = false) = buildString {
        append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<meta name=\"referrer\" content=\"no-referrer\">")
        append("<title>").append(htmlEscape(title)).append("</title><style>").append(STYLE).append("</style></head><body><main>")
        append("<h1>").append(htmlEscape(title)).append("</h1><p class=\"by\">Klex by KruxSYS</p>")
        append(body)
        append("</main>")
        if (script) append("<script>").append(SCRIPT).append("</script>")
        append("</body></html>")
    }

    /**
     * The form for [spec], posting back to `/link` with [code]. [values] refills non-secret fields after an
     * error; password fields are never echoed back.
     */
    fun form(spec: LinkSpec, code: String, error: String? = null, values: Map<String, String> = emptyMap()): String {
        val method = values[LinkSpec.FIELD_METHOD]?.takeIf { m -> spec.methods.any { it.id == m } }
            ?: spec.methods.firstOrNull()?.id.orEmpty()
        val body = buildString {
            append("<p>").append(htmlEscape(spec.intro)).append("</p>")
            if (error != null) append("<p class=\"err\">").append(htmlEscape(error)).append("</p>")
            append("<form method=\"post\" action=\"/link\" autocomplete=\"off\">")
            append("<input type=\"hidden\" name=\"c\" value=\"").append(htmlEscape(code)).append("\">")
            if (spec.methods.size > 1) {
                append("<fieldset><legend>Sign in with</legend>")
                for (m in spec.methods) {
                    append("<label><input type=\"radio\" name=\"method\" value=\"").append(htmlEscape(m.id)).append('"')
                    if (m.id == method) append(" checked")
                    append("> ").append(htmlEscape(m.label)).append("</label>")
                }
                append("</fieldset>")
            } else if (spec.methods.size == 1) {
                append("<input type=\"hidden\" name=\"method\" value=\"").append(htmlEscape(spec.methods[0].id)).append("\">")
            }
            for (f in spec.fields) {
                val id = "f_" + f.name
                append("<div")
                if (f.methods.isNotEmpty()) append(" data-methods=\"").append(htmlEscape(f.methods.joinToString(" "))).append('"')
                append("><label for=\"").append(htmlEscape(id)).append("\">").append(htmlEscape(f.label))
                if (f.methods.isNotEmpty() && spec.methods.size > 1) {
                    val names = spec.methods.filter { it.id in f.methods }.joinToString(" or ") { it.label }
                    append(" <span class=\"hint\">(for ").append(htmlEscape(names)).append(")</span>")
                }
                append("</label><input id=\"").append(htmlEscape(id)).append("\" name=\"").append(htmlEscape(f.name))
                append("\" type=\"").append(inputType(f.kind)).append('"')
                if (!f.secret) values[f.name]?.let { append(" value=\"").append(htmlEscape(it)).append('"') }
                f.hint?.let { append(" placeholder=\"").append(htmlEscape(it)).append('"') }
                append(" autocapitalize=\"off\" spellcheck=\"false\"></div>")
            }
            append("<button type=\"submit\">").append(htmlEscape(spec.submitLabel)).append("</button></form>")
        }
        return page(spec.title, body, script = spec.methods.size > 1)
    }

    fun done(spec: LinkSpec, linkedAs: String): String =
        page(spec.title, "<p class=\"ok\">${htmlEscape(spec.doneLabel)} ${htmlEscape(linkedAs)}.</p><p>${htmlEscape(spec.doneNote)}</p>")

    fun message(title: String, text: String): String = page(title, "<p>${htmlEscape(text)}</p>")

    private fun inputType(kind: FieldKind) = when (kind) {
        // ✅ Not type="url": browsers then refuse "seerr.local:5055" without a scheme, which the app accepts.
        FieldKind.URL -> "text\" inputmode=\"url"
        FieldKind.EMAIL -> "email"
        FieldKind.PASSWORD -> "password"
        FieldKind.TEXT -> "text"
    }
}
