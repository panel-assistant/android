// How each configurable gesture is done, as a short looping drawing of a panel: one definition keyed by
// trigger id, shared by this app's Configure page and Panel Assistant's All panels Gestures card (Panel
// Assistant's frontend copies this file byte for byte with sync-widgets.mjs). The motion is the gx-* rules in
// info.css's shared component region; under prefers-reduced-motion the drawing stands still, its trail and
// arrow still showing the way. Classic script: it declares one global and touches nothing else.
var PaneldGestureAnimation = (function () {
  var NS = "http://www.w3.org/2000/svg";
  // The screen is 10..110 x 10..70 inside a 120 x 80 panel. Per gesture: an edge band, the fingers' start
  // points, and a move (its gx-m-<trigger> keyframes in info.css end at the same offset), a tap or a hold.
  var GESTURES = {
    edge_top: { band: [10, 10, 100, 6], fingers: [[60, 13]], move: [0, 30] },
    edge_left: { band: [10, 10, 6, 60], fingers: [[13, 40]], move: [34, 0] },
    edge_right: { band: [104, 10, 6, 60], fingers: [[107, 40]], move: [-34, 0] },
    two_left: { fingers: [[78, 33], [78, 47]], move: [-36, 0] },
    two_right: { fingers: [[42, 33], [42, 47]], move: [36, 0] },
    two_up: { fingers: [[53, 56], [67, 56]], move: [0, -30] },
    two_down: { fingers: [[53, 24], [67, 24]], move: [0, 30] },
    two_double_tap: { fingers: [[53, 40], [67, 40]], tap: true },
    hold_top_left: { fingers: [[20, 19]], hold: true },
    hold_top_right: { fingers: [[100, 19]], hold: true },
    hold_bottom_left: { fingers: [[20, 61]], hold: true },
    hold_bottom_right: { fingers: [[100, 61]], hold: true },
    wave: { wave: true }
  };
  var TILES = [[16, 16, 40, 20], [62, 16, 42, 20], [16, 42, 26, 22], [48, 42, 56, 22]];

  function node(doc, tag, attrs, parent) {
    var el = doc.createElementNS(NS, tag);
    for (var name in attrs) if (Object.prototype.hasOwnProperty.call(attrs, name)) el.setAttribute(name, String(attrs[name]));
    if (parent) parent.appendChild(el);
    return el;
  }

  function finger(doc, parent, x, y, className) {
    var group = node(doc, "g", { "class": className }, parent);
    node(doc, "circle", { "class": "gx-halo", cx: x, cy: y, r: 7 }, group);
    node(doc, "circle", { "class": "gx-finger", cx: x, cy: y, r: 4 }, group);
    return group;
  }

  // The drawing for one trigger, or null for a trigger this file does not know. label names it for a
  // screen reader (the gesture's own name); the drawing is otherwise decorative.
  function svg(doc, trigger, label) {
    if (!Object.prototype.hasOwnProperty.call(GESTURES, trigger)) return null;
    var g = GESTURES[trigger];
    var root = node(doc, "svg", { "class": g.wave ? "gx gx-dark" : "gx", viewBox: "0 0 120 80", role: "img", "aria-label": label || trigger });
    node(doc, "rect", { "class": "gx-body", x: 2, y: 2, width: 116, height: 76, rx: 7 }, root);
    node(doc, "rect", { "class": "gx-screen", x: 10, y: 10, width: 100, height: 60, rx: 2 }, root);
    if (!g.wave) for (var t = 0; t < TILES.length; t++) {
      node(doc, "rect", { "class": "gx-tile", x: TILES[t][0], y: TILES[t][1], width: TILES[t][2], height: TILES[t][3], rx: 2 }, root);
    }
    if (g.band) node(doc, "rect", { "class": "gx-band", x: g.band[0], y: g.band[1], width: g.band[2], height: g.band[3] }, root);
    var i, x, y;
    if (g.move) {
      var len = Math.sqrt(g.move[0] * g.move[0] + g.move[1] * g.move[1]), ux = g.move[0] / len, uy = g.move[1] / len;
      for (i = 0; i < g.fingers.length; i++) {
        x = g.fingers[i][0]; y = g.fingers[i][1];
        var ex = x + g.move[0], ey = y + g.move[1];
        node(doc, "path", { "class": "gx-trail", d: "M" + x + " " + y + "L" + ex + " " + ey, pathLength: 1 }, root);
        node(doc, "path", { "class": "gx-tip", d: "M" + (ex + ux * 5) + " " + (ey + uy * 5) + "L" + (ex - uy * 3.5) + " " + (ey + ux * 3.5) + "L" + (ex + uy * 3.5) + " " + (ey - ux * 3.5) + "Z" }, root);
        finger(doc, root, x, y, "gx-m-" + trigger);
      }
    } else if (g.tap) {
      for (i = 0; i < g.fingers.length; i++) {
        x = g.fingers[i][0]; y = g.fingers[i][1];
        node(doc, "circle", { "class": "gx-ripple", cx: x, cy: y, r: 6 }, root);
        finger(doc, root, x, y, "gx-tap");
      }
      var times = node(doc, "text", { "class": "gx-times", x: 60, y: 64, "text-anchor": "middle" }, root);
      times.textContent = "×2";
    } else if (g.hold) {
      x = g.fingers[0][0]; y = g.fingers[0][1];
      node(doc, "circle", { "class": "gx-ring", cx: x, cy: y, r: 7, pathLength: 1, transform: "rotate(-90 " + x + " " + y + ")" }, root);
      finger(doc, root, x, y, "gx-press");
    } else {
      node(doc, "circle", { "class": "gx-glow", cx: 60, cy: 6, r: 4 }, root);
      node(doc, "circle", { "class": "gx-sensor", cx: 60, cy: 6, r: 1.6 }, root);
      var hand = node(doc, "g", { transform: "translate(0 6) rotate(-12 0 30)" }, node(doc, "g", { "class": "gx-hand" }, root));
      node(doc, "rect", { x: -13, y: 22, width: 26, height: 30, rx: 10 }, hand);
      var fingersX = [-10, -3.5, 3, 9.5];
      for (i = 0; i < fingersX.length; i++) {
        node(doc, "rect", { x: fingersX[i] - 2.6, y: i === 0 || i === 3 ? 14 : 8, width: 5.2, height: 22, rx: 2.6 }, hand);
      }
      node(doc, "rect", { x: 11, y: 28, width: 5, height: 16, rx: 2.5, transform: "rotate(-35 13 36)" }, hand);
    }
    return root;
  }

  return { triggers: Object.keys(GESTURES), svg: svg };
})();
