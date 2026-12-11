// Optional UI scale for DevTools on small screens: devtools_app.html?ui_scale=1.15
(function () {
  var scale = parseFloat(new URLSearchParams(location.search).get('ui_scale') || '1');
  if (scale > 0 && scale !== 1) {
    document.documentElement.style.zoom = String(scale);
  }
})();
