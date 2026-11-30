/*
 * The KPI renderer for the Datapipelines dashboard runtime (#10, the implementation spec's §10.3).
 * Registered on load as renderer kind `kpi`, major version `1` — the value the E2E fixtures seed.
 *
 * ## The rendering rule
 * The value and the comparison value are DATA: `textContent`, never `innerHTML`. Every element is
 * created from the card's OWN document (D14), so the client works inside a frame it was not loaded in.
 *
 * ## The configuration (Dashboards §2.1.2's kpi schema)
 * `value` (the path the binding fills), optional `format` (`number|integer|percent|currency`, or
 * `currency(XXX)` with an ISO 4217 code), optional `unit` (≤ 16 chars, the schema's bound) and
 * optional `comparison` (`{label, value}` — the comparison value is bound through the SAME map). A
 * zero KPI renders (a zero is a value, not `no-data`).
 *
 * ## Formatting (D6)
 * A number is written by the runtime's seam (`context.format.number`), never by this file. The
 * currency code is read from the format: `currency(XXX)` passes that code, and the bare `currency`
 * passes the named `BARE_CURRENCY_CODE` constant (`"USD"`), its meaning for older documents (#1126).
 */
(function () {
  "use strict";

  var REGISTERED = false;

  function create(context) {
    var host = context.host;
    var fmt = context.format || null;
    var occurrence = context.occurrence || {};
    var stored = occurrence.config || {};
    var doc = (host && host.ownerDocument) || (typeof document !== "undefined" ? document : null);
    var root = null;

    var BARE_CURRENCY_CODE = "USD";
    var CURRENCY_FORM = /^currency\(([A-Z]{3})\)$/;

    function currencyCode(format) {
      if (typeof format !== "string") return null;
      var match = CURRENCY_FORM.exec(format);
      return match ? match[1] : null;
    }

    function format(value, format) {
      if (value === null || value === undefined || value === "") return "";
      switch (format) {
        case "integer":
          return fmt ? fmt.number(value, { style: "integer" }) : String(value);
        case "percent":
          return fmt ? fmt.number(value, { style: "percent" }) : String(value);
        case "currency":
          return fmt ? fmt.number(value, { style: "currency", currency: BARE_CURRENCY_CODE }) : String(value);
        default: {
          var code = currencyCode(format);
          if (code) {
            return fmt ? fmt.number(value, { style: "currency", currency: code }) : String(value);
          }
          return fmt ? fmt.number(value, { style: "number" }) : String(value);
        }
      }
    }

    function build() {
      root = doc.createElement("div");
      root.className = "dp-dashboard-kpi";
      var value = doc.createElement("div");
      value.className = "dp-dashboard-kpi-value";
      var number = doc.createElement("span");
      number.className = "dp-dashboard-kpi-number";
      value.appendChild(number);
      root.appendChild(value);
      if (stored.unit) {
        var unit = doc.createElement("span");
        unit.className = "dp-dashboard-kpi-unit";
        unit.textContent = " " + String(stored.unit);
        value.appendChild(unit);
      }
      if (stored.comparison) {
        var comparison = doc.createElement("div");
        comparison.className = "dp-dashboard-kpi-comparison";
        var comparisonLabel = doc.createElement("span");
        comparisonLabel.className = "dp-dashboard-kpi-comparison-label";
        comparisonLabel.textContent =
          stored.comparison.label !== undefined && stored.comparison.label !== null ? String(stored.comparison.label) : "";
        var comparisonValue = doc.createElement("span");
        comparisonValue.className = "dp-dashboard-kpi-comparison-value";
        comparison.appendChild(comparisonLabel);
        comparison.appendChild(comparisonValue);
        root.appendChild(comparison);
      }
      host.appendChild(root);
    }

    return {
      renderData: function (occurrenceRef, rows, bindings) {
        var bound = bindings || {};
        if (!rows || rows === 0) return Promise.resolve("no-data");
        if (!root) build();
        var array = Object.prototype.hasOwnProperty.call(bound, "value") ? bound.value : bound[stored.value];
        var value = Array.isArray(array) ? array[0] : null;
        var numberElement = root.querySelector(".dp-dashboard-kpi-number");
        numberElement.textContent = format(value, stored.format);
        if (stored.comparison) {
          var comparisonArray = Object.prototype.hasOwnProperty.call(bound, "comparison.value")
            ? bound["comparison.value"]
            : bound[stored.comparison.value];
          var comparisonValue = Array.isArray(comparisonArray) ? comparisonArray[0] : null;
          var target = root.querySelector(".dp-dashboard-kpi-comparison-value");
          if (target) target.textContent = format(comparisonValue, stored.format);
        }
        return Promise.resolve("rendered");
      },
      resize: function () {},
      dispose: function () {
        if (root && root.parentNode) root.parentNode.removeChild(root);
        root = null;
      },
    };
  }

  var api = {
    register: function (dashboard) {
      if (REGISTERED || !dashboard) return;
      dashboard.registerRenderer({ kind: "kpi", version: "1", create: create });
      REGISTERED = true;
    },
  };

  if (typeof module !== "undefined" && module.exports) module.exports = api; // node --test
  if (typeof window !== "undefined") {
    window.DatapipelinesDashboardKpi = api;
    api.register(window.DatapipelinesDashboard);
  }
})();
