/*
 * The tour's endpoint cards: a summary, the Kotlin behind the route (highlighted here, on the
 * server), and a Run control that puts the live response into the card.
 *
 * Shared by two pages — the home page loads one chapter's cards at a time, and /htmx swaps the same
 * fragment into its panel — which is why this is its own file rather than part of either.
 *
 * Pedagogical focus: the same progressive enhancement as the notes form, at its smallest. A GET
 * card's Run control is an ordinary link to the route (open it and you get the JSON). htmx is told
 * to fetch that same URL and put the response text into the card instead:
 *
 *     <a href="/tour/variables?name=Kodee" hx-get="/tour/variables?name=Kodee"
 *        hx-target="next .result" hx-swap="textContent">
 *
 * `textContent`, not `innerHTML`: a route's output is data, and data must never be parsed as HTML.
 * The /tour routes themselves are untouched and know nothing about any of this.
 *
 * Kotlin note: `Regex.findAll` returns a lazy `Sequence<MatchResult>` (see /tour/sequences), and
 * the tokenizer picks a class with `when` over which capture group matched.
 */
package dev.michaellamb.tutorial.home

import dev.michaellamb.tutorial.catalog.EndpointCard
import dev.michaellamb.tutorial.catalog.chapterCards
import dev.michaellamb.tutorial.catalog.chapterTitles
import dev.michaellamb.tutorial.catalog.swaggerHref
import kotlinx.html.ButtonType
import kotlinx.html.CODE
import kotlinx.html.CommonAttributeGroupFacade
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.h3
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.span
import kotlinx.html.summary
import kotlinx.html.textArea
import kotlinx.html.ul

private const val KEYWORDS =
    "fun|val|var|if|else|when|is|return|sealed|data|class|object|interface|suspend|coroutineScope|async|await|" +
        "listOf|mapOf|with|let|run|apply|also|true|false|null|in|for|while|inline|reified|out|override|infix|by|" +
        "runCatching|generateSequence"

// One pass, four alternatives, in priority order: a comment swallows everything to the end of its
// line, a string swallows keywords inside it, and so on. Tokenising once avoids highlighting a
// keyword inside a string that was already wrapped.
private val TOKEN = Regex("""(//[^\n]*)|("(?:[^"\\]|\\.)*")|(\b\d+(?:\.\d+)?\b)|(\b(?:$KEYWORDS)\b)""")

/**
 * Emits [source] as text and `<span class="kw|str|num|com">` tokens. Everything goes through the
 * DSL, so it is escaped; concatenating the emitted text gives back [source] exactly.
 */
internal fun CODE.highlightedKotlin(source: String) {
    var last = 0
    for (match in TOKEN.findAll(source)) {
        if (match.range.first > last) +source.substring(last, match.range.first)
        val kind = when {
            match.groups[1] != null -> "com"
            match.groups[2] != null -> "str"
            match.groups[3] != null -> "num"
            else -> "kw"
        }
        span(kind) { +match.value }
        last = match.range.last + 1
    }
    if (last < source.length) +source.substring(last)
}

/** A Run control puts the response into the result box that follows it in the same card. */
private fun CommonAttributeGroupFacade.intoResult() {
    attributes["hx-target"] = "next .result"
    attributes["hx-swap"] = "textContent"
}

internal fun FlowContent.endpointCard(card: EndpointCard) {
    // No ids anywhere in a card: /htmx can append the same chapter twice, and every target here is
    // relative ("next .result"), so each copy still writes into itself.
    div("card") {
        attributes["hx-ext"] = "tour-run" // see static/js/tour-run.js
        div("card-head") {
            span("method ${card.method.lowercase()}") { +card.method }
            span("path") { +card.path }
        }
        p("summary") { +card.summary }
        details {
            summary { +"source" }
            pre("kotlin") { code { highlightedKotlin(card.snippet) } }
        }
        if (card.requestBody != null) {
            div("field") {
                label { +"request body" }
                textArea(classes = "request-body") {
                    rows = "3"
                    +card.requestBody
                }
            }
        }
        div("button-row") {
            if (card.requestBody == null) {
                a(href = card.path, classes = "button primary run") {
                    attributes["hx-get"] = card.path
                    intoResult()
                    +"Run ▶"
                }
            } else {
                // A JSON body can't be sent by a plain link or form, so this one needs htmx: the
                // extension sends the textarea's text as the request body, exactly as typed.
                button(type = ButtonType.button, classes = "primary run") {
                    attributes["hx-post"] = card.path
                    intoResult()
                    +"Run ▶"
                }
            }
            a(href = swaggerHref(card.method, card.path), classes = "docs-link") { +"Docs ↗" }
        }
        pre("result") { +"" }
    }
}

/**
 * One chapter's cards, as htmx receives them from GET /htmx/chapter/{name}. [servedToHtmx] is
 * printed so the header round-trip is visible: open the URL directly and it says false.
 */
internal fun FlowContent.chapterFragment(chapter: String, servedToHtmx: Boolean) {
    val cards = chapterCards(chapter)
    div("fragment") {
        p("meta") { +"$chapter — ${cards.size} routes · served to an htmx request: $servedToHtmx" }
        div("cards") { cards.forEach { endpointCard(it) } }
    }
}

/**
 * What a chapter is before its cards arrive, and all it ever is without JavaScript: every route as
 * a link, with its summary and Docs link. htmx swaps the cards in when the chapter scrolls into view.
 */
internal fun FlowContent.chapterPlaceholder(chapter: String) {
    div("chapter") {
        h3 { +(chapterTitles[chapter] ?: chapter) }
        div("chapter-body") {
            attributes["hx-get"] = "/htmx/chapter/$chapter"
            attributes["hx-trigger"] = "revealed"
            attributes["hx-swap"] = "innerHTML"
            ul("route-index") {
                chapterCards(chapter).forEach { card ->
                    li {
                        span("method ${card.method.lowercase()}") { +card.method }
                        if (card.requestBody == null) a(href = card.path, classes = "path") { +card.path } else span("path") { +card.path }
                        span("summary") { +card.summary }
                        a(href = swaggerHref(card.method, card.path), classes = "docs-link") { +"Docs ↗" }
                    }
                }
            }
        }
    }
}

/** The palette and everything a card needs. Both pages that show cards start their CSS with this. */
internal val TOUR_CARD_CSS = """
:root {
  --bg: #1e1f22;
  --bg-elev: #2b2d30;
  --bg-elev-2: #313438;
  --border: #3a3d41;
  --text: #bcbec4;
  --text-dim: #868a91;
  --kw: #cf8e6d;
  --str: #6aab73;
  --num: #2aacb8;
  --com: #7a7e85;
  --get: #6aab73;
  --post: #cf8e6d;
  --put: #6897bb;
  --delete: #c75450;
  --accent: #5394ec;
}
.cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(360px, 1fr)); gap: 16px; }
.card {
  background: var(--bg-elev);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.card-head { display: flex; align-items: center; gap: 10px; }
.method {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 8px;
  border-radius: 3px;
  letter-spacing: 0.5px;
}
.method.get { background: rgba(106,171,115,0.15); color: var(--get); }
.method.post { background: rgba(207,142,109,0.15); color: var(--post); }
.method.put { background: rgba(104,151,187,0.15); color: var(--put); }
.method.delete { background: rgba(199,84,80,0.15); color: var(--delete); }
.path { color: #e6e6e6; word-break: break-all; }
.summary { color: var(--text-dim); margin: 0; font-size: 13px; }

details { background: var(--bg-elev-2); border-radius: 4px; padding: 6px 10px; }
details summary { cursor: pointer; color: var(--text-dim); font-size: 12px; user-select: none; }
details[open] summary { margin-bottom: 6px; }
pre.kotlin {
  margin: 0;
  padding: 10px;
  background: #181a1d;
  border-radius: 4px;
  overflow-x: auto;
  font-size: 12.5px;
  line-height: 1.5;
}
pre.kotlin .kw { color: var(--kw); }
pre.kotlin .str { color: var(--str); }
pre.kotlin .num { color: var(--num); }
pre.kotlin .com { color: var(--com); font-style: italic; }

.field { display: flex; flex-direction: column; gap: 4px; }
.field label { font-size: 11px; color: var(--text-dim); text-transform: uppercase; letter-spacing: 0.5px; }
textarea, input[type=text] {
  font-family: inherit;
  font-size: 13px;
  background: #181a1d;
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 4px;
  padding: 8px 10px;
  resize: vertical;
}
textarea:focus, input[type=text]:focus { outline: none; border-color: var(--accent); }

.button-row { display: flex; gap: 8px; flex-wrap: wrap; }
button {
  font-family: inherit;
  font-size: 13px;
  padding: 6px 14px;
  border-radius: 4px;
  cursor: pointer;
  border: 1px solid var(--border);
  background: var(--bg-elev-2);
  color: var(--text);
}
button:hover { border-color: var(--accent); color: #fff; }
button.primary { background: var(--accent); border-color: var(--accent); color: #fff; }
button.primary:hover { background: #6aa3f0; }
button.ghost { background: transparent; }
.docs-link {
  font-size: 12px;
  align-self: center;
  color: var(--text-dim);
  text-decoration: none;
  border-bottom: 1px dotted var(--border);
}
.docs-link:hover { color: var(--accent); border-bottom-color: var(--accent); }
button.danger { color: var(--delete); border-color: var(--delete); }
/* A link that sits in a button row: same box as a button, still a link without JavaScript. */
a.button { font-size: 13px; padding: 6px 14px; border-radius: 4px; border: 1px solid var(--border); color: var(--text); }
a.button:hover { border-color: var(--accent); color: #fff; text-decoration: none; }
.notes-list form { margin: 0; }
.form-error { margin: 0; color: var(--delete); font-size: 13px; }
.notes-notice { align-self: center; color: var(--get); font-size: 12px; }

pre.result {
  margin: 0;
  padding: 10px;
  background: #181a1d;
  border-radius: 4px;
  overflow-x: auto;
  font-size: 12.5px;
  min-height: 0;
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
}
pre.result:empty { display: none; }
pre.result.err { color: var(--delete); }

pre.result.err { color: var(--delete); }
a.button { text-decoration: none; }
a.button.primary { background: var(--accent); border-color: var(--accent); color: #fff; }
a.button.primary:hover { background: #6aa3f0; }
/* htmx puts this class on the element that issued a request, for as long as it is in flight. */
.run.htmx-request { opacity: 0.55; }
.fragment > .meta { color: var(--text-dim); font-size: 12px; margin: 0 0 10px; }
.chapter { margin-top: 20px; }
.chapter h3 { font-size: 14px; color: #e6e6e6; margin: 0 0 10px; font-weight: 600; }
.route-index { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 6px; }
.route-index li { display: flex; align-items: baseline; gap: 10px; flex-wrap: wrap; }
""".trimIndent() + "\n"
