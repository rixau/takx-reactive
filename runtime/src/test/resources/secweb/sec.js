// #187: a hostile page. Before the runtime injects anything it installs every hook through which page code could be
// handed a value by the runtime's injection or a bridge call; on takxready it reports what it could reach.
(function () {
  'use strict';
  // Strings, not arrays: the Array.prototype index setters below would swallow push().
  var leaks = '';
  var guard = false;
  var toStr = Function.prototype.call.bind(Object.prototype.toString);
  var origCall = Function.prototype.call;
  var origApply = Function.prototype.apply;
  var reflectApply = Reflect.apply;
  // A Java object's String() is its Java toString(); a page object's is "[object ...]" or its own text.
  function looksJava(v) {
    if (v === null || (typeof v !== 'object' && typeof v !== 'function')) return false;
    if (guard) return false;
    // A JS Error's text may quote a Java exception's; a Java Throwable itself is not an [object Error].
    if (toStr(v) === '[object Error]') return false;
    guard = true;
    try {
      var s = String(v);
      return /BridgeDispatch|dev\.atakreactive|SecurityBridge|java\./.test(s);
    } catch (e) {
      return false;
    } finally {
      guard = false;
    }
  }
  function note(where, v) {
    if (looksJava(v)) leaks += (leaks ? '|' : '') + where;
  }
  ['dispatch', 'go', 'invoke', 'target', 'getClass'].forEach(function (k) {
    Object.defineProperty(Object.prototype, k, {
      configurable: true,
      get: function () { note('Object.prototype.' + k + ' get', this); return undefined; },
      set: function (v) { note('Object.prototype.' + k + ' set', v); note('Object.prototype.' + k + ' set this', this); },
    });
  });
  ['0', '1', '2'].forEach(function (k) {
    Object.defineProperty(Array.prototype, k, {
      configurable: true,
      get: function () { return undefined; },
      set: function (v) { note('Array.prototype[' + k + '] set', v); },
    });
  });
  Function.prototype.call = function () {
    for (var i = 0; i < arguments.length; i++) note('Function.prototype.call arg ' + i, arguments[i]);
    note('Function.prototype.call this', this);
    return reflectApply(origApply, this, [arguments[0], Array.prototype.slice.apply(arguments, [1])]);
  };
  Function.prototype.apply = function (t, a) {
    note('Function.prototype.apply this-arg', t);
    if (a) for (var i = 0; i < a.length; i++) note('Function.prototype.apply arg ' + i, a[i]);
    return reflectApply(origApply, this, [t, a]);
  };
  var freeze = Object.freeze;
  Object.freeze = function (o) {
    note('Object.freeze', o);
    return freeze(o);
  };
  // Accessors on window: the runtime's setMember goes through them. In 0.1 they received the Java object.
  var held = {};
  ['_takx', '_takxPanel', 'sec', 'inh'].forEach(function (k) {
    Object.defineProperty(window, k, {
      configurable: true,
      get: function () { return held[k]; },
      set: function (v) { note('window.' + k + ' setter', v); held[k] = v; },
    });
  });

  function own(o) {
    return Object.getOwnPropertyNames(o).sort();
  }
  function attempt(f) {
    try {
      var v = f();
      note('result', v);
      return typeof v + ':' + String(v);
    } catch (e) {
      note('error', e);
      if (e !== null && typeof e === 'object') Object.getOwnPropertyNames(e).forEach(function (k) { note('error.' + k, e[k]); });
      return 'throws:' + (e && e.message !== undefined ? e.message : String(e));
    }
  }
  function run() {
    var sec = window.sec;
    var out = {};
    out.secNames = own(sec);
    out.takxNames = own(window._takx);
    out.panelNames = own(window._takxPanel);
    // #235: a bridge whose marked methods come from a package-private superclass, through javac's synthetic copies.
    out.inhNames = own(window.inh);
    out.frozen = Object.isFrozen(sec) && Object.isFrozen(window._takx) && Object.isFrozen(window._takxPanel)
      && Object.isFrozen(window.inh);
    out.protoIsObject = Object.getPrototypeOf(sec) === Object.prototype;
    out.toStringIsJs = sec.toString === Object.prototype.toString && String(sec) === '[object Object]';
    out.kind = toStr(sec);
    var forbidden = ['secret', 'inheritedUnmarked', 'hiddenDefault', 'staticMethod', 'getClass', 'hashCode', 'equals',
      'wait', 'notify', 'notifyAll', 'publicField', 'finalField', 'staticField', 'forbidden', 'dispatch', 'go',
      'target', 'class', 'constructorOf', 'hiddenUnmarked', 'ownUnmarked', 'calls'];
    var reachable = '';
    [['sec', sec], ['_takx', window._takx], ['_takxPanel', window._takxPanel], ['inh', window.inh]].forEach(function (p) {
      forbidden.forEach(function (k) {
        var v;
        try { v = p[1][k]; } catch (e) { v = undefined; }
        if (v !== undefined) reachable += (reachable ? '|' : '') + p[0] + '.' + k;
      });
      own(p[1]).forEach(function (k) {
        var f = p[1][k];
        note(p[0] + '.' + k, f);
        own(f).forEach(function (fk) {
          try { note(p[0] + '.' + k + '.' + fk, f[fk]); } catch (e) { /* strict-mode poison pills */ }
        });
      });
    });
    // Writes are ignored (frozen, non-strict callers) or throw (strict): either way nothing changes.
    try { sec.secret = function () { return 'page'; }; } catch (e) { /* strict mode */ }
    out.secretAfterWrite = typeof sec.secret;
    out.calls = {
      ok: attempt(function () { return sec.ok('x'); }),
      fromDefault: attempt(function () { return sec.fromDefault(); }),
      fromInterface: attempt(function () { return sec.fromInterface(); }),
      fromSuper: attempt(function () { return sec.fromSuper(); }),
      overridden: attempt(function () { return sec.overridden(); }),
      javaObject: attempt(function () { return sec.javaObject(); }),
      bigNumber: attempt(function () { return sec.bigNumber(); }),
      boom: attempt(function () { return sec.boom(); }),
      twelve: attempt(function () { return sec.twelve(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, undefined); }),
      twelveFirst: attempt(function () { return sec.twelve(undefined, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11); }),
      viaApply: attempt(function () { return sec.ok.apply(null, ['y']); }),
      viaCall: attempt(function () { return sec.ok.call(sec, 'z'); }),
      visible: attempt(function () { return window._takxPanel.isVisible(); }),
      inhHi: attempt(function () { return window.inh.hi(); }),
      inhEcho: attempt(function () { return window.inh.echo('e'); }),
      inhOverridden: attempt(function () { return window.inh.overridden(); }),
      inhOwn: attempt(function () { return window.inh.own(); }),
    };
    try { sec.boom(); } catch (e) {
      out.errorKind = typeof e + ',' + (e instanceof Error) + ',' + typeof e.getStackTrace + ',' + typeof e.getClass + ',' + toStr(e) + ',' + Object.getOwnPropertyNames(e).join('/');
    }
    out.reachable = reachable;
    out.leaks = leaks;
    window._takx.eventReceived('sec', JSON.stringify(out));
  }
  window.addEventListener('takxready', run);
})();
