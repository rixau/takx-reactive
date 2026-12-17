// #187: argument and return conversion of a custom bridge, as the page sees it. ConversionFxTest compares the
// result with a golden file recorded from 0.1's direct exposure (WebKit calling the object itself).
(function () {
  function describe(v) {
    if (v === null) return 'null';
    if (v === undefined) return 'undefined';
    var t = typeof v;
    if (t === 'number' && Object.is(v, -0)) return 'number:-0';
    if (t === 'object' || t === 'function') return t + (Array.isArray(v) ? ':array' : '');
    return t + ':' + String(v);
  }
  function attempt(f) {
    try {
      return describe(f());
    } catch (e) {
      return 'throws:' + (e && e.message !== undefined ? e.message : String(e));
    }
  }
  function run() {
    var b = window.conv;
    var out = {};
    var inputs = {
      str: ['x'], empty: [''], numStr: ['5'], int: [5], frac: [1.5], neg: [-1], big: [3000000000], tru: [true],
      fals: [false], nul: [null], undef: [undefined], obj: [{ a: 1 }], arr: [[1, 2]], missing: [],
      n256: [256], n2p31: [2147483648], inf: [Infinity], negHalf: [-0.5], hex: ['0x10'], spaced: [' 7 '],
      negZero: [-0], strUndef: ['undefined'], n65: [65], nNeg129: [-129],
    };
    var oneArg = ['echoString', 'echoInt', 'echoLong', 'echoDouble', 'echoFloat', 'echoBoolean', 'echoBoxedInt',
      'echoBoxedLong', 'echoBoxedDouble', 'echoBoxedBoolean', 'echoObject', 'echoShort', 'echoByte', 'echoChar',
      'echoBoxedFloat', 'echoBoxedShort', 'echoBoxedByte', 'echoBoxedChar', 'echoNumber', 'echoJSObject'];
    oneArg.forEach(function (m) {
      Object.keys(inputs).forEach(function (k) {
        out[m + '(' + k + ')'] = attempt(function () { return b[m].apply(b, inputs[k]); });
      });
    });
    out['two(a,b)'] = attempt(function () { return b.two('a', 'b'); });
    out['two(a)'] = attempt(function () { return b.two('a'); });
    out['two(a,b,c)'] = attempt(function () { return b.two('a', 'b', 'c'); });
    out['json(obj)'] = attempt(function () { return b.echoString(JSON.stringify({ k: 'v', n: [1, 2] })); });
    ['retString', 'retEmpty', 'retNullString', 'retInt', 'retLong', 'retDouble', 'retBoolean', 'retBoxedInt',
      'retBoxedNull', 'retVoid', 'retUnicode', 'retChar', 'retFloat', 'retShort', 'retByte', 'retBoxedLong',
      'retBoxedDouble', 'retBoxedBoolean', 'retObjectString', 'retFloatNaN'].forEach(function (m) {
      out[m] = attempt(function () { return b[m](); });
    });
    out['retJSObjectEcho'] = attempt(function () { var o = { z: 1 }; return b.retJSObjectEcho(o) === o ? 'same' : 'other'; });
    out.boom = attempt(function () { return b.boom(); });
    out.boomChecked = attempt(function () { return b.boomChecked(); });
    out.boomNullMessage = attempt(function () { return b.boomNullMessage(); });
    window._takx.eventReceived('conv', JSON.stringify(out));
  }
  window.addEventListener('takxready', run);
})();
