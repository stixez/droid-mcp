package io.droidmcp.core.transport

import io.droidmcp.core.BrowserPairing

/** The page [BrowserPairing] serves: one file, nothing loaded from elsewhere. */
internal object PairingPage {

    /** Allows only this page's own style and script (by [nonce]) and requests back to the phone. */
    fun contentSecurityPolicy(nonce: String): String =
        "default-src 'none'; style-src 'nonce-$nonce'; script-src 'nonce-$nonce'; connect-src 'self'; " +
            "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

    fun html(text: BrowserPairing.PageText, nonce: String): String = """
<!DOCTYPE html>
<html lang="${text.language.escaped()}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>droid-mcp</title>
<style nonce="$nonce">
:root { color-scheme: light dark; }
body { font: 16px/1.5 system-ui, sans-serif; max-width: 44rem; margin: 12vh auto 4rem; padding: 0 1.5rem; }
h1 { font-size: 1.5rem; }
#code { font: 600 3rem/1.2 ui-monospace, monospace; letter-spacing: .08em; margin: 1.5rem 0; }
pre { font: .875rem/1.5 ui-monospace, monospace; white-space: pre-wrap; overflow-wrap: anywhere; padding: 1rem; margin: .5rem 0; border-radius: .75rem; background: color-mix(in srgb, CanvasText 8%, Canvas); }
h2 { font-size: 1rem; margin: 1.5rem 0 0; }
button { font: inherit; padding: .4rem 1rem; }
</style>
</head>
<body data-ended="${text.ended.escaped()}" data-connected="${text.connected.escaped()}" data-once="${text.once.escaped()}" data-copy="${text.copy.escaped()}" data-copied="${text.copied.escaped()}">
<h1>${text.title.escaped()}</h1>
<main id="main" aria-live="polite">
<div id="code"></div>
<p>${text.compare.escaped()}</p>
</main>
<noscript><p>${text.needsScript.escaped()}</p></noscript>
<script nonce="$nonce">
"use strict";
const words = document.body.dataset;
const main = document.getElementById("main");
function add(tag, content) {
  const element = document.createElement(tag);
  element.textContent = content;
  main.append(element);
  return element;
}
function end() {
  main.replaceChildren();
  add("p", words.ended);
}
function show(snippets) {
  main.replaceChildren();
  add("p", words.connected);
  for (const snippet of snippets) {
    add("h2", snippet.label);
    const block = add("pre", snippet.text);
    add("button", words.copy).addEventListener("click", (event) => {
      // navigator.clipboard isn't there over plain HTTP.
      const range = document.createRange();
      range.selectNodeContents(block);
      const selection = getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
      if (document.execCommand("copy")) event.target.textContent = words.copied;
    });
  }
  add("p", words.once);
}
async function run() {
  const asked = await fetch("/pair", { method: "POST" });
  if (!asked.ok) return end();
  const { ticket, code } = await asked.json();
  document.getElementById("code").textContent = code.slice(0, 3) + " " + code.slice(3);
  let failures = 0;
  while (true) {
    await new Promise((resolve) => setTimeout(resolve, 1500));
    let answer;
    try {
      const response = await fetch("/pair/answer", { method: "POST", headers: { "Pairing-Ticket": ticket } });
      if (!response.ok) return end();
      answer = await response.json();
      failures = 0;
    } catch (error) {
      if (++failures > 5) return end();
      continue;
    }
    if (answer.snippets) return show(answer.snippets);
  }
}
run().catch(end);
</script>
</body>
</html>
""".trimStart()

    private fun String.escaped(): String =
        replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
