(function () {
  "use strict";

  var form = document.querySelector("form[data-preview-exchange-form]");
  if (!form || form.getAttribute("data-preview-consumed") === "true") {
    return;
  }

  var mode = form.getAttribute("data-preview-mode");
  if (mode === "iframe") {
    var frameName = form.getAttribute("data-preview-frame");
    if (frameName) {
      form.setAttribute("target", frameName);
    }
    form.setAttribute("data-preview-consumed", "true");
    form.submit();
    window.setTimeout(function () {
      var tokenInput = form.querySelector("input[name='handoff']");
      if (tokenInput) {
        tokenInput.value = "";
        tokenInput.disabled = true;
      }
      var submitButton = form.querySelector("button[type='submit']");
      if (submitButton) {
        submitButton.disabled = true;
      }
    }, 0);
  }
})();
