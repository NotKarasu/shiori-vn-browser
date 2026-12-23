// Puts text into whatever field the user last tapped. TEXT is replaced by the app.
(function (text) {
  var e = document.activeElement;
  try {
    while (e) {
      if (e.tagName === 'IFRAME') e = e.contentDocument.activeElement;
      else if (e.shadowRoot && e.shadowRoot.activeElement) e = e.shadowRoot.activeElement;
      else break;
    }
  } catch (crossOrigin) { return false; }
  if (!e) return false;
  if (e.tagName === 'INPUT' || e.tagName === 'TEXTAREA') {
    if (e.readOnly || e.disabled) return false;
    var proto = e.tagName === 'INPUT' ? HTMLInputElement.prototype : HTMLTextAreaElement.prototype;
    var value = e.value, start = e.selectionStart, end = e.selectionEnd;
    // The native setter plus an input event, so frameworks notice the change.
    Object.getOwnPropertyDescriptor(proto, 'value').set.call(e,
        typeof start === 'number' ? value.slice(0, start) + text + value.slice(end) : text);
    e.dispatchEvent(new Event('input', { bubbles: true }));
    e.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  }
  return !!(e.isContentEditable && document.execCommand('insertText', false, text));
})(TEXT)
