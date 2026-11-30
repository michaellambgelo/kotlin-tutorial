/*
 * The only hand-written JavaScript this service serves: an htmx extension for the tour cards'
 * Run controls (enabled by hx-ext="tour-run" on each card).
 *
 * htmx can do everything else these pages need from attributes alone. It cannot do two things:
 *
 *  1. Send a textarea's text as the raw request body. The two POST cards let you edit JSON by
 *     hand, including `null` and deliberately broken JSON, which the server must receive
 *     untouched. htmx's stock json-enc extension builds an object from named form fields, so it
 *     can express neither.
 *  2. Show an error response in one place only. htmx's response handling is page-wide; here a
 *     400 from a card belongs in that card's result box and nowhere else.
 *
 * Cached with `no-cache` (revalidated on every load) because this file's name has no version in
 * it — see plugins/Http.kt.
 */
htmx.defineExtension('tour-run', {
  onEvent: function (name, evt) {
    if (name === 'htmx:configRequest' && evt.detail.verb !== 'get') {
      evt.detail.headers['Content-Type'] = 'application/json';
    }
    if (name === 'htmx:beforeSwap') {
      var xhr = evt.detail.xhr;
      evt.detail.shouldSwap = true; // errors included: the response body is the lesson
      evt.detail.isError = false;
      evt.detail.target.classList.toggle('err', xhr.status >= 400);
      // The code only: HTTP/2 (the public site, behind Cloudflare) has no reason phrase to show.
      evt.detail.serverResponse = '// HTTP ' + xhr.status + '\n' + evt.detail.serverResponse;
    }
    if (name === 'htmx:sendError') {
      // No response at all (server down, network gone): say so instead of leaving the card unchanged.
      var result = evt.detail.elt.closest('.card').querySelector('.result');
      result.classList.add('err');
      result.textContent = '// request failed: no response from the server';
    }
    return true;
  },
  encodeParameters: function (xhr, parameters, elt) {
    var body = elt.closest('.card').querySelector('textarea.request-body');
    return body ? body.value : null;
  }
});
