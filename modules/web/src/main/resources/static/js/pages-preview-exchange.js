(function () {
  "use strict";

  var form = document.querySelector("form[data-preview-exchange-form]");
  if (!form) {
    return;
  }

  var mode = form.getAttribute("data-preview-mode");
  if (mode === "iframe") {
    var frameName = form.getAttribute("data-preview-frame");
    if (frameName) {
      form.setAttribute("target", frameName);
    }
    form.submit();
  }
})();
