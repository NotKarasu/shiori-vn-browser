// Copies a site's localStorage and small IndexedDB stores out, and puts them back.
// Plain ES5 plus Promise, so old TV WebViews can run it. Results are picked up by polling,
// which avoids exposing any app object to the page.
(function () {
  if (window.__shiori) return;
  var MARKER = '__shiori_marker';
  var RECORD_MAX = 4 * 1048576, TOTAL_MAX = 8 * 1048576, MAX_RECORDS = 5000;
  var jobs = {};

  function tag(v) { return Object.prototype.toString.call(v).slice(8, -1); }

  // Rough byte size, used to leave game assets alone before encoding anything.
  function size(v, depth) {
    if (depth > 40) throw new Error('too deep');
    if (typeof v === 'string') return v.length * 2;
    if (v === null || typeof v !== 'object') return 8;
    if (v.byteLength !== undefined) return v.byteLength;
    var t = tag(v), n = 16;
    if (t === 'Blob' || t === 'File') return v.size;
    if (t === 'Map' || t === 'Set') {
      v.forEach(function (a, b) { n += size(a, depth + 1) + (t === 'Map' ? size(b, depth + 1) : 0); });
      return n;
    }
    for (var k in v) if (Object.prototype.hasOwnProperty.call(v, k)) n += k.length * 2 + size(v[k], depth + 1);
    return n;
  }

  function toBase64(bytes) {
    var s = '';
    for (var i = 0; i < bytes.length; i += 32768) {
      s += String.fromCharCode.apply(null, bytes.subarray(i, i + 32768));
    }
    return btoa(s);
  }

  function fromBase64(text) {
    var s = atob(text), out = new Uint8Array(s.length);
    for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
    return out;
  }

  function readBlob(blob) {
    return new Promise(function (ok, fail) {
      var r = new FileReader();
      r.onload = function () { ok(toBase64(new Uint8Array(r.result))); };
      r.onerror = function () { fail(r.error); };
      r.readAsArrayBuffer(blob);
    });
  }

  // Primitives stay as they are; everything else becomes an array that starts with its type.
  function encode(v) {
    if (v === undefined) return Promise.resolve(['U']);
    if (typeof v === 'number' && !isFinite(v)) return Promise.resolve(['N', String(v)]);
    if (v === null || /^(string|number|boolean)$/.test(typeof v)) return Promise.resolve(v);
    var t = tag(v);
    if (t === 'Date') return Promise.resolve(['D', v.getTime()]);
    if (t === 'ArrayBuffer') return Promise.resolve(['B', t, toBase64(new Uint8Array(v))]);
    if (v.buffer && v.byteLength !== undefined) {
      return Promise.resolve(['B', t, toBase64(new Uint8Array(v.buffer, v.byteOffset, v.byteLength))]);
    }
    if (t === 'Blob') return readBlob(v).then(function (d) { return ['L', v.type, d]; });
    if (t === 'File') return readBlob(v).then(function (d) { return ['F', v.name, v.type, v.lastModified, d]; });
    var items = [];
    if (t === 'Array') { v.forEach(function (x) { items.push(encode(x)); }); return all('A', items); }
    if (t === 'Set') { v.forEach(function (x) { items.push(encode(x)); }); return all('S', items); }
    if (t === 'Map') {
      v.forEach(function (x, k) { items.push(Promise.all([encode(k), encode(x)])); });
      return all('M', items);
    }
    if (t === 'Object') {
      Object.keys(v).forEach(function (k) { items.push(Promise.all([k, encode(v[k])])); });
      return all('O', items);
    }
    return Promise.reject(new Error('unsupported ' + t));
  }

  function all(type, items) {
    return Promise.all(items).then(function (done) { return [type, done]; });
  }

  function decode(v) {
    if (v === null || typeof v !== 'object') return v;
    var t = v[0];
    if (t === 'U') return undefined;
    if (t === 'N') return Number(v[1]);
    if (t === 'D') return new Date(v[1]);
    if (t === 'B') {
      var bytes = fromBase64(v[2]);
      if (v[1] === 'ArrayBuffer') return bytes.buffer;
      var Type = window[v[1]];
      return new Type(bytes.buffer, 0, bytes.length / (Type.BYTES_PER_ELEMENT || 1));
    }
    if (t === 'L') return new Blob([fromBase64(v[2])], { type: v[1] });
    if (t === 'F') return new File([fromBase64(v[4])], v[1], { type: v[2], lastModified: v[3] });
    if (t === 'A') return v[1].map(decode);
    if (t === 'S') return new Set(v[1].map(decode));
    if (t === 'M') return new Map(v[1].map(function (p) { return [decode(p[0]), decode(p[1])]; }));
    var o = {};
    v[1].forEach(function (p) { o[p[0]] = decode(p[1]); });
    return o;
  }

  function open(name, version, upgrade) {
    return new Promise(function (ok, fail) {
      var r = version ? indexedDB.open(name, version) : indexedDB.open(name);
      r.onupgradeneeded = function () { if (upgrade) upgrade(r.result); };
      r.onsuccess = function () { ok(r.result); };
      r.onerror = function () { fail(r.error); };
      r.onblocked = function () { fail(new Error('blocked')); };
    });
  }

  // Resolves to the raw records, or null if the store is too big to be save data.
  function readStore(db, name, budget) {
    return new Promise(function (ok, fail) {
      var store = db.transaction(name, 'readonly').objectStore(name);
      var info = {
        name: name, keyPath: store.keyPath, autoIncrement: store.autoIncrement, bytes: 0,
        indexes: [].slice.call(store.indexNames).map(function (i) {
          var x = store.index(i);
          return { name: i, keyPath: x.keyPath, unique: x.unique, multiEntry: x.multiEntry };
        }),
        records: []
      };
      var cursor = store.openCursor();
      cursor.onerror = function () { fail(cursor.error); };
      cursor.onsuccess = function () {
        var c = cursor.result;
        if (!c) return ok(info);
        try {
          var n = size(c.value, 0);
          info.bytes += n;
          if (n > RECORD_MAX || info.bytes > budget || info.records.length >= MAX_RECORDS) return ok(null);
        } catch (e) { return ok(null); }
        info.records.push([c.key, c.value]);
        c['continue']();
      };
    });
  }

  function encodeStore(info) {
    return Promise.all(info.records.map(function (r) {
      return Promise.all([encode(r[0]), encode(r[1])]);
    })).then(function (records) { info.records = records; return info; });
  }

  function each(list, step) {
    return list.reduce(function (p, item) { return p.then(function () { return step(item); }); },
        Promise.resolve());
  }

  function dumpIdb() {
    var out = { dbs: [], skipped: [] }, left = TOTAL_MAX;
    if (!window.indexedDB) return Promise.resolve(out);
    if (!indexedDB.databases) return Promise.resolve({ dbs: [], skipped: [], unsupported: true });
    return indexedDB.databases().then(function (found) {
      found.sort(function (a, b) { return a.name < b.name ? -1 : 1; });
      return each(found, function (entry) {
        return open(entry.name).then(function (db) {
          var copy = { name: entry.name, version: db.version, stores: [] };
          return each([].slice.call(db.objectStoreNames), function (name) {
            return readStore(db, name, left).then(function (info) {
              if (!info) { out.skipped.push(entry.name + '/' + name); return; }
              return encodeStore(info).then(function () {
                left -= info.bytes;
                delete info.bytes;
                copy.stores.push(info);
              });
            })['catch'](function () { out.skipped.push(entry.name + '/' + name); });
          }).then(function () {
            db.close();
            if (copy.stores.length) out.dbs.push(copy);
          });
        });
      });
    }).then(function () { return out; });
  }

  // Replaces the contents of the stores in the copy, one transaction per database. Stores that
  // were not copied are left alone. A missing database is created with its original layout.
  function restoreDb(copy) {
    return open(copy.name).then(function (db) {
      var fresh = db.objectStoreNames.length === 0;
      if (!fresh) return db;
      db.close();
      return new Promise(function (ok) {
        var r = indexedDB.deleteDatabase(copy.name);
        r.onsuccess = r.onerror = r.onblocked = function () { ok(); };
      }).then(function () {
        return open(copy.name, copy.version, function (made) {
          copy.stores.forEach(function (s) {
            var options = { autoIncrement: s.autoIncrement };
            if (s.keyPath !== null) options.keyPath = s.keyPath;
            var store = made.createObjectStore(s.name, options);
            s.indexes.forEach(function (i) {
              store.createIndex(i.name, i.keyPath, { unique: i.unique, multiEntry: i.multiEntry });
            });
          });
        });
      });
    }).then(function (db) {
      return new Promise(function (ok, fail) {
        var names = copy.stores.map(function (s) { return s.name; });
        var tx = db.transaction(names, 'readwrite');
        tx.oncomplete = function () { db.close(); ok(); };
        tx.onerror = tx.onabort = function () { db.close(); fail(tx.error); };
        try {
          copy.stores.forEach(function (s) {
            var store = tx.objectStore(s.name);
            store.clear();
            s.records.forEach(function (r) {
              if (s.keyPath !== null) store.put(decode(r[1]));
              else store.put(decode(r[1]), decode(r[0]));
            });
          });
        } catch (e) { tx.abort(); }
      });
    });
  }

  function local() {
    var data = {};
    for (var i = 0; i < localStorage.length; i++) {
      var k = localStorage.key(i);
      if (k !== MARKER) data[k] = localStorage.getItem(k);
    }
    return data;
  }

  function finish(id, promise) {
    promise.then(function (value) { jobs[id] = JSON.stringify({ ok: true, value: value }); })
        ['catch'](function (e) { jobs[id] = JSON.stringify({ ok: false, error: String(e) }); });
  }

  window.__shiori = {
    // full = include IndexedDB
    dump: function (id, full) {
      finish(id, new Promise(function (ok) { ok(local()); }).then(function (data) {
        var result = { origin: location.origin, data: data };
        if (!full) return result;
        return dumpIdb().then(function (idb) { result.idb = idb; return result; });
      }));
    },
    restore: function (id, origin, backup) {
      finish(id, new Promise(function (ok) {
        if (location.origin !== origin) throw new Error('wrong site');
        ok(each((backup.idb && backup.idb.dbs) || [], restoreDb));
      }).then(function () {
        localStorage.clear();
        for (var k in backup.data) localStorage.setItem(k, backup.data[k]);
        localStorage.setItem(MARKER, '1');
        return true;
      }));
    },
    take: function (id) {
      var r = jobs[id];
      if (r === undefined) return null;
      delete jobs[id];
      return r;
    }
  };
})();
