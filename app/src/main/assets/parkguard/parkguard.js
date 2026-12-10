/* Parkguard · lokale Erfassung
 *
 * Laeuft komplett in der App und arbeitet gegen die App-Schnittstelle window.Parkguard.*
 * (siehe ParkguardBruecke.kt). Netz wird nur fuer Schichtbeginn (Schichtpaket) und die
 * Hintergrund-Uebertragung gebraucht; Erfassen, Fotografieren, Drucken und Abschliessen
 * gehen immer.
 *
 * Ansichten (Hash):  #erfassen · #erfassen/<id> (Fall in Arbeit bearbeiten / Korrektur)
 *                    #fall/<id> · #faelle (nur offene) · #verlauf (alles) · #einrichtung
 */
(function () {
  'use strict';

  // ------------------------------------------------------------------ Grundlagen
  var $ = function (id) { return document.getElementById(id); };
  var inhalt = $('inhalt');
  var paket = null;          // Schichtpaket (Objekte, Katalog, Whitelist, Historie, Zahlung)
  var status = {};           // letzter Stand von Parkguard.status()
  var pos = null;            // letzte GPS-Position {lat, lon, genau, zeit}

  function app() { return window.Parkguard || null; }

  /** Ruft eine Methode der App-Schnittstelle auf und liefert das Ergebnis als Objekt. */
  function pg(name) {
    var a = app(), args = Array.prototype.slice.call(arguments, 1);
    if (!a || typeof a[name] !== 'function') return { ok: false, fehler: 'App-Schnittstelle fehlt (' + name + ')' };
    try {
      var r = a[name].apply(a, args);
      if (typeof r === 'string') { try { return JSON.parse(r); } catch (e) { return r; } }
      return r;
    } catch (e) { return { ok: false, fehler: String((e && e.message) || e) }; }
  }

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function zwei(n) { return (n < 10 ? '0' : '') + n; }
  function uhr(ms) { if (!ms) return '–'; var d = new Date(ms); return zwei(d.getHours()) + ':' + zwei(d.getMinutes()); }
  function datum(ms) { var d = new Date(ms); return zwei(d.getDate()) + '.' + zwei(d.getMonth() + 1) + '.' + d.getFullYear(); }
  function heuteIso() { var d = new Date(); return d.getFullYear() + '-' + zwei(d.getMonth() + 1) + '-' + zwei(d.getDate()); }
  function jetztLokal() { var d = new Date(); return heuteIso() + 'T' + zwei(d.getHours()) + ':' + zwei(d.getMinutes()); }
  function tatzeitText(t) {
    if (!t || t.length < 16) return t || '–';
    return t.substr(8, 2) + '.' + t.substr(5, 2) + '.' + t.substr(0, 4) + ' ' + t.substr(11, 5) + ' Uhr';
  }
  function betragText(b) { return (b == null || b === '') ? '' : Number(b).toFixed(2).replace('.', ',') + ' €'; }
  function kzNorm(k) { return String(k || '').toUpperCase().replace(/[^A-Z0-9ÄÖÜ]/g, ''); }

  var meldTimer = null;
  function melde(text, art) {
    var m = $('meldung');
    m.textContent = text; m.className = 'meldung ' + (art || ''); m.hidden = false;
    clearTimeout(meldTimer);
    meldTimer = setTimeout(function () { m.hidden = true; }, art === 'fehler' ? 6000 : 3500);
  }

  function speicherLesen(k) { try { return localStorage.getItem(k); } catch (e) { return null; } }
  function speicherSchreiben(k, v) { try { if (v == null) localStorage.removeItem(k); else localStorage.setItem(k, v); } catch (e) { } }

  // ------------------------------------------------------------------ Schichtpaket
  function paketLaden() {
    var r = pg('schichtpaket');
    paket = (r && r.ok && r.paket) ? r.paket : null;
    adrCache = {};
    return paket;
  }
  /** Entfernung lesbar: bis 999 m in Metern, darueber in km. */
  function entf(m) { return m < 1000 ? m + ' m' : (m < 10000 ? (m / 1000).toFixed(1).replace('.', ',') : Math.round(m / 1000)) + ' km'; }
  /** Testgelaende: in Parkhub als Testobjekt markiert – dort geht Erfassen ueberall, Faelle sind Testfaelle. */
  /** Tatort fuer Ticket und Fall: Adresse des Objekts (sonst Strasse, Ort) + optionale genauere Angabe. */
  function tatortVon(o, zusatz) {
    if (!o) return '';
    var at = adrTeile(o);
    var basis = String(o.adresse || '').trim() || [at.strasse, at.ort === 'Ohne Ort' ? '' : at.ort].filter(Boolean).join(', ');
    return basis ? basis + (zusatz ? ', ' + zusatz : '') : '';
  }
  function testObjekt(o) { return !!(o && o.testobjekt === true); }
  function objekte() { return (paket && paket.objekte) || []; }
  /** Text fuer den Vergleich: klein, ss statt ß, "Straße/Strasse/Str." einheitlich, ohne Satzzeichen. */
  function normText(s) {
    return String(s || '').toLowerCase().replace(/ß/g, 'ss').replace(/[äöü]/g, function (c) { return { 'ä': 'ae', 'ö': 'oe', 'ü': 'ue' }[c]; })
      .replace(/stra?sse\b|str\b\.?/g, 'str').replace(/[.,;:()\/-]/g, ' ').replace(/\s+/g, ' ').trim();
  }
  /** Trifft die Eingabe den Anfang eines Wortes (oder das Ganze)? "dro" -> "Drontheimer Str 2". */
  function wortAnfang(text, q) {
    if (!q) return true;
    if (text.indexOf(q) === 0) return true;
    return (' ' + text).indexOf(' ' + q) >= 0;
  }
  /** Stadt und Strasse eines Objekts: aus Feldern ort/strasse, sonst aus "Strasse Nr, PLZ Ort". */
  var adrCache = {};
  function adrTeile(o) {
    var k = String(o.kba);
    if (adrCache[k]) return adrCache[k];
    var adr = String(o.adresse || '').trim(), strasse = o.strasse || '', ort = o.ort || '', m;
    if (!ort || !strasse) {
      m = adr.match(/^(.*?)[,\s]+(\d{5})\s+(.+)$/);
      if (m) { strasse = strasse || m[1].replace(/,\s*$/, '').trim(); ort = ort || m[3].trim(); }
      else if (adr.indexOf(',') > 0) {
        var t = adr.split(',');
        ort = ort || t[t.length - 1].replace(/\d{5}/, '').trim();
        strasse = strasse || t.slice(0, -1).join(',').trim();
      } else strasse = strasse || adr;
    }
    ort = ort.replace(/^\d{5}\s*/, '').trim() || 'Ohne Ort';
    return (adrCache[k] = { ort: ort, strasse: strasse || o.name || ('Objekt ' + k) });
  }
  function staedte() {
    var s = {};
    objekte().forEach(function (o) { s[adrTeile(o).ort] = 1; });
    return Object.keys(s).sort(function (a, b) { return a.localeCompare(b, 'de'); });
  }
  function katalog() { return (paket && paket.katalog) || []; }
  function objektZu(kba) { return objekte().filter(function (o) { return String(o.kba) === String(kba); })[0] || null; }
  function tatbestandZu(code) { return katalog().filter(function (t) { return String(t.code) === String(code); })[0] || null; }

  // ------------------------------------------------------------------ GPS
  function abstandM(a, b, c, d) {
    var R = 6371000, r = Math.PI / 180;
    var x = Math.sin((c - a) * r / 2), y = Math.sin((d - b) * r / 2);
    var h = x * x + Math.cos(a * r) * Math.cos(c * r) * y * y;
    return Math.round(2 * R * Math.asin(Math.sqrt(h)));
  }
  /** Lage zum Objekt: null = keine Pruefung moeglich (kein GPS am Objekt oder kein Standort). */
  function lageZu(o) {
    if (!o || !o.gps || o.gps.lat == null || o.gps.lon == null || !pos || Date.now() - pos.zeit > 120000) return null;
    var m = abstandM(pos.lat, pos.lon, o.gps.lat, o.gps.lon), radius = o.gps.radius_m || 150;
    return { meter: m, radius: radius, drin: m - Math.min(pos.genau || 0, 100) <= radius };
  }
  function gpsStarten() {
    if (!navigator.geolocation) return;
    try {
      navigator.geolocation.watchPosition(function (p) {
        pos = { lat: p.coords.latitude, lon: p.coords.longitude, genau: Math.round(p.coords.accuracy), zeit: Date.now() };
        if (window.PG_erfassung && PG_erfassung.gpsNeu) PG_erfassung.gpsNeu();
      }, function () { }, { enableHighAccuracy: true, maximumAge: 15000, timeout: 30000 });
    } catch (e) { }
  }

  // ------------------------------------------------------------------ Statusleiste
  function statusAktualisieren() {
    var s = pg('status');
    if (!s || !s.ok) return;
    status = s;
    var netz = $('st-netz');
    netz.className = s.online ? 'on' : 'off';
    netz.innerHTML = '<span class="punkt"></span>' + (s.online ? (s.wlan ? 'Online (WLAN)' : 'Online') : 'Offline');
    var w = $('st-wartend');
    w.textContent = s.wartend ? (s.wartend + (s.wartend === 1 ? ' Fall wartet' : ' Fälle warten')) : 'nichts offen';
    w.className = s.wartend ? 'warten' : '';
    $('st-abgleich').textContent = 'Abgleich ' + (s.letzter_abgleich ? (new Date(s.letzter_abgleich).toDateString() === new Date().toDateString()
      ? uhr(s.letzter_abgleich) : datum(s.letzter_abgleich) + ' ' + uhr(s.letzter_abgleich)) : '–');
    $('st-btn').disabled = !s.online || !s.wartend;
    $('ma-anzeige').textContent = s.ma_nr ? ('MA ' + s.ma_nr) : '';

    var sp = $('sperre');
    if (s.paket_da && !s.erfassung_erlaubt) {
      sp.hidden = false;
      sp.textContent = 'Seit über 24 Stunden kein Abgleich – neue Fälle sind gesperrt. Bitte ins WLAN und „Schicht beginnen" bzw. „Paket aktualisieren".';
    } else sp.hidden = true;

    var offen = pg('meineFaelle');
    var n = (offen && offen.ok && offen.faelle) ? offen.faelle.length : 0;
    var z = $('zahl-offen'); z.hidden = !n; z.textContent = n;
    if (window.PG_schicht) PG_schicht();
  }

  function jetztUebertragen() {
    var r = pg('jetztUebertragen');
    melde(r && r.ok ? 'Übertragung gestartet …' : ((r && r.fehler) || 'Übertragung nicht möglich'), r && r.ok ? 'ok' : 'fehler');
    setTimeout(statusAktualisieren, 4000);
  }

  // ------------------------------------------------------------------ Schicht
  function schichtBoxHtml() {
    var an = !!status.schicht_aktiv;
    var unter = paket ? ('Schichtpaket vom ' + (status.letzter_abgleich ? datum(status.letzter_abgleich) + ' ' + uhr(status.letzter_abgleich) : '–')
      + ' · ' + objekte().length + ' Objekt' + (objekte().length === 1 ? '' : 'e')
      + (status.letzter_abgleich ? ' · offline-bereit bis ' + uhr(status.letzter_abgleich + 24 * 3600 * 1000) + (new Date(status.letzter_abgleich + 24 * 3600 * 1000).toDateString() !== new Date().toDateString() ? ' (morgen)' : '') : ''))
      : 'Noch kein Schichtpaket auf dem Gerät';
    return '<div class="schicht-box ' + (an ? 'an' : '') + '" id="schicht-box">'
      + '<span class="txt">' + (an ? 'Schicht läuft seit ' + uhr(status.schicht_start) + ' Uhr' : 'Keine Schicht aktiv')
      + '<small>' + esc(unter) + '</small></span>'
      + '<button type="button" id="schicht-btn" class="' + (an ? 'ende' : 'start') + '" onclick="PG.schicht()">'
      + (an ? 'Schicht beenden' : 'Schicht beginnen') + '</button></div>';
  }
  window.PG_schicht = function () {
    var box = $('schicht-box');
    if (box && !$('schicht-btn').disabled) box.outerHTML = schichtBoxHtml();
  };

  function schicht() {
    if (!pg('eingerichtet')) { melde('Gerät ist noch nicht eingerichtet.', 'fehler'); location.hash = '#einrichtung'; return; }
    var ende = !!status.schicht_aktiv;
    if (ende) {
      if (!confirm('Schicht jetzt beenden?' + (status.wartend ? '\n\n' + status.wartend + ' Fall/Fälle sind noch nicht übertragen – das passiert automatisch, sobald das Handy im WLAN ist.' : ''))) return;
      var r = pg('schichtBeenden');
      melde(r && r.ok ? 'Schicht beendet.' + (r.wartend ? ' ' + r.wartend + ' warten auf Übertragung.' : '') : ((r && r.fehler) || 'Fehler'), r && r.ok ? 'ok' : 'fehler');
      statusAktualisieren(); ansicht();
      return;
    }
    if (!confirm('Schicht jetzt beginnen?\n\nDafür braucht das Handy einmal Netz (am besten WLAN): offene Fälle werden übertragen und das Schichtpaket geladen.')) return;
    var btn = $('schicht-btn'); if (btn) { btn.disabled = true; btn.textContent = 'Schicht wird gestartet …'; }
    pg('schichtBeginnen');
  }

  /** Antwort der App auf schichtBeginnen() / paketAktualisieren(). */
  window.parkguardSchichtpaket = function (json) {
    var r; try { r = typeof json === 'string' ? JSON.parse(json) : json; } catch (e) { r = { ok: false, fehler: 'Antwort unlesbar' }; }
    var btn = $('schicht-btn'); if (btn) btn.disabled = false;
    if (r && r.ok) {
      paketLaden();
      melde(r.nur_paket ? 'Daten geladen.' : r.offline ? 'Schicht begonnen (ohne Netz, mit den gespeicherten Daten).' : 'Schicht begonnen – Paket geladen (MA ' + r.ma_nr + ').', 'ok');
    } else {
      var t = (r && r.fehler) || 'unbekannter Fehler';
      melde('Schichtpaket nicht geladen: ' + t + (paket ? ' – Erfassung läuft mit dem gespeicherten Paket weiter.' : ''), 'fehler');
    }
    statusAktualisieren(); ansicht();
  };

  function paketAktualisieren() {
    melde('Lade Schichtpaket …');
    pg('paketAktualisieren');
  }

  // ------------------------------------------------------------------ Kamera
  /**
   * Oeffnet die Live-Kamera fuer eine Foto-Art. Jeder Ausloeser liefert ein JPEG an fertigBild(blob).
   * Ohne Kamera-Zugriff faellt sie auf die native Kamera-App (Dateiauswahl) zurueck.
   */
  function kamera(titel, fertigBild, beiEnde) {
    var stream = null;
    function dateiWeg() {
      var inp = $('datei-foto');
      inp.onchange = function () {
        if (inp.files && inp.files[0]) fertigBild(inp.files[0]);
        inp.value = '';
        if (beiEnde) beiEnde();
      };
      inp.click();
    }
    if (!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia)) { dateiWeg(); return; }
    var hg = document.createElement('div');
    hg.className = 'kamera-hg';
    hg.innerHTML = '<div class="titel"><span>' + esc(titel) + '</span><span id="kam-zahl">0 Fotos</span></div>'
      + '<video playsinline autoplay muted></video>'
      + '<div class="leiste"><button type="button" class="ausloeser">⚫ Auslöser</button><button type="button" class="fertig">Fertig</button></div>'
      + '<div class="blitz"></div>';
    var video = hg.querySelector('video'), zahl = 0;
    function schliessen() {
      if (stream) stream.getTracks().forEach(function (t) { t.stop(); });
      if (hg.parentNode) hg.parentNode.removeChild(hg);
      if (beiEnde) beiEnde();
    }
    hg.querySelector('.fertig').onclick = schliessen;
    hg.querySelector('.ausloeser').onclick = function () {
      if (!video.videoWidth) return;
      var c = document.createElement('canvas');
      c.width = video.videoWidth; c.height = video.videoHeight;
      c.getContext('2d').drawImage(video, 0, 0, c.width, c.height);
      var b = hg.querySelector('.blitz'); b.style.opacity = '.7'; setTimeout(function () { b.style.opacity = '0'; }, 120);
      c.toBlob(function (blob) {
        if (!blob) return;
        zahl++; hg.querySelector('#kam-zahl').textContent = zahl + (zahl === 1 ? ' Foto' : ' Fotos');
        fertigBild(blob);
      }, 'image/jpeg', 0.9);
    };
    navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: 'environment' }, width: { ideal: 1920 }, height: { ideal: 1080 } }, audio: false })
      .then(function (s) {
        stream = s; document.body.appendChild(hg); video.srcObject = s;
        var p = video.play(); if (p && p.catch) p.catch(function () { });
      })
      .catch(function () { dateiWeg(); });
  }

  function blobZuDataUrl(blob) {
    return new Promise(function (res, rej) {
      var fr = new FileReader();
      fr.onload = function () { res(fr.result); };
      fr.onerror = function () { rej(fr.error); };
      fr.readAsDataURL(blob);
    });
  }

  /** Speichert ein Foto sofort am Fall (mit Standort). */
  function fotoAblegen(fallId, art, blob, lage) {
    return blobZuDataUrl(blob).then(function (url) {
      var l = lage || pos;
      var r = pg('fotoSpeichern', fallId, art, url, l ? l.lat : NaN, l ? l.lon : NaN);
      if (!r || !r.ok) throw new Error((r && r.fehler) || 'Foto nicht gespeichert');
      return r;
    });
  }

  // ------------------------------------------------------------------ Dialog
  function dialog(html, beiOffen) {
    var hg = document.createElement('div');
    hg.className = 'dialog-hg';
    hg.innerHTML = '<div class="dialog">' + html + '</div>';
    hg.addEventListener('click', function (e) { if (e.target === hg) zu(); });
    function zu() { if (hg.parentNode) hg.parentNode.removeChild(hg); }
    document.body.appendChild(hg);
    if (beiOffen) beiOffen(hg, zu);
    return zu;
  }

  // ------------------------------------------------------------------ Status-Texte
  var STATUS = {
    in_arbeit: ['In Arbeit – noch nicht gedruckt', 'orange'],
    gedruckt: ['Gedruckt – Ticketfoto fehlt', 'rot'],
    abgeschlossen: ['Wartet auf Übertragung', 'blau'],
    storniert_vor_ort: ['Storniert vor Ort', ''],
    uebertragen: ['Übertragen', 'gruen']
  };
  function statusChip(f) {
    var s = STATUS[f.status] || [f.status, ''];
    var txt = s[0], farbe = s[1];
    var d = f.daten || {};
    if (f.status === 'in_arbeit' && d.weggefahren) { txt = 'Weggefahren – Foto leere Stelle fehlt'; farbe = 'rot'; }
    if (f.status === 'storniert_vor_ort') txt = 'Storniert vor Ort – wartet';
    if (f.status === 'uebertragen' && f.geloescht) txt = 'Übertragen';
    else if (f.status === 'uebertragen') txt = 'Übertragen – Fotos folgen im WLAN';
    var chips = '<span class="chip ' + farbe + '">' + esc(txt) + '</span>';
    if (d.weggefahren && f.status !== 'in_arbeit') chips += ' <span class="chip gelb">weggefahren</span>';
    if (f.korrektur_von && f.korrektur_von !== null) chips += ' <span class="chip gelb">Korrektur</span>';
    if (f.letzter_fehler) chips += ' <span class="chip rot">Fehler bei Übertragung</span>';
    return chips;
  }

  // ------------------------------------------------------------------ Ansicht: Erfassen
  var FOTO_SLOTS = [
    { art: 'kennzeichen', titel: 'Kennzeichen (vorne und hinten)', pflicht: true, min: 2 },
    { art: 'gesamt', titel: 'Gesamtansicht Fahrzeug', pflicht: true, min: 3 },
    { art: 'schild', titel: 'Beschilderung / Situation', pflicht: false, min: 0 }
  ];

  function ansichtErfassen(fallId) {
    paketLaden();
    var bestehend = null, bestFotos = [];
    if (fallId) {
      var r = pg('fall', fallId);
      if (!r || !r.ok || !r.fall) { inhalt.innerHTML = '<p>Fall nicht gefunden.</p>'; return; }
      bestehend = r.fall; bestFotos = r.fotos || [];
      if (bestehend.status !== 'in_arbeit') { location.replace('#fall/' + fallId); return; }
    }
    var d = bestehend ? bestehend.daten : null;
    var korrektur = bestehend && bestehend.korrektur_von ? bestehend.korrektur_von : null;
    var korrInfo = '';
    if (korrektur) {
      var alt = pg('fall', korrektur);
      var ak = alt && alt.ok && alt.fall ? alt.fall : null;
      var g = ak && ak.daten && ak.daten.storno_vor_ort ? ak.daten.storno_vor_ort.grund : '';
      korrInfo = '<div class="warnung w-gelb">Korrektur vor Ort' + (ak && ak.aktenzeichen ? ' zu Aktenzeichen ' + esc(ak.aktenzeichen) : '')
        + ': bitte ' + (g === 'adresse' ? 'den Tatort' : 'das Kennzeichen') + ' berichtigen, neu fotografieren und ein neues Ticket drucken.</div>';
    }

    if (!paket) {
      inhalt.innerHTML = schichtBoxHtml()
        + '<div class="warnung w-rot">Noch keine Daten (Objekte, Tatbestände) auf dem Gerät. Bitte einmal mit Netz laden – danach geht die Erfassung auch ohne Netz.</div>'
        + '<button type="button" class="knopf haupt" onclick="PG.paketAktualisieren()">Daten laden</button>';
      return;
    }

    var entwurf = null;
    if (!bestehend) { try { entwurf = JSON.parse(speicherLesen('pg-entwurf') || 'null'); } catch (e) { entwurf = null; } }
    var v = d || entwurf || {};
    var letztesObjekt = speicherLesen('pg-objekt');

    var slotsHtml = FOTO_SLOTS.map(function (s) {
      return '<div class="foto-slot" id="slot-' + s.art + '">'
        + '<div class="foto-slot-kopf"><div><b>' + esc(s.titel) + '</b><br><span class="pflicht" id="pf-' + s.art + '">'
        + (s.pflicht ? 'Pflicht: mind. ' + s.min + ' Fotos' : 'optional') + '</span></div>'
        + '<button type="button" class="kamera" data-art="' + s.art + '">📷 Foto</button></div>'
        + '<div class="vorschau" id="vs-' + s.art + '"></div></div>';
    }).join('');

    inhalt.innerHTML = (bestehend ? '' : schichtBoxHtml())
      + '<h1>' + (bestehend ? (korrektur ? 'Neuerfassung (Korrektur)' : 'Fall bearbeiten') : 'Fall aufnehmen') + '</h1>'
      + korrInfo
      + '<form class="form-mob" id="f" autocomplete="off">'
      + '<div id="obj-wahl"></div>'
      + '<div id="obj-gewaehlt"></div>'
      + '<div id="obj-lage"></div>'

      + '<label>Tatbestand</label>'
      + '<input id="tb-such" type="search" placeholder="Nummer oder Stichwort – z. B. 31 oder Höchstparkdauer">'
      + '<div class="auswahl" id="tb-liste"></div>'
      + '<div id="tb-gewaehlt"></div>'

      + '<label>Kennzeichen</label>'
      + '<div class="kz-eingabe">'
      + '<input id="kz-ort" maxlength="3" placeholder="HRO" aria-label="Ort">'
      + '<span class="strich">–</span>'
      + '<input id="kz-bu" maxlength="2" placeholder="AB" aria-label="Buchstaben" style="max-width:62px">'
      + '<input id="kz-za" maxlength="5" inputmode="numeric" placeholder="123" aria-label="Zahlen" style="max-width:80px">'
      + '<select id="kz-suffix" aria-label="Zusatz" style="max-width:52px"><option value="">–</option><option>E</option><option>H</option></select>'
      + '<input id="kz-land" maxlength="3" list="laender" placeholder="D" aria-label="Land" style="max-width:58px">'
      + '</div>'
      + '<datalist id="laender"><option value="D">Deutschland</option><option value="PL">Polen</option><option value="CZ">Tschechien</option>'
      + '<option value="NL">Niederlande</option><option value="DK">Dänemark</option><option value="A">Österreich</option><option value="F">Frankreich</option>'
      + '<option value="CH">Schweiz</option><option value="B">Belgien</option><option value="L">Luxemburg</option><option value="LT">Litauen</option>'
      + '<option value="LV">Lettland</option><option value="RO">Rumänien</option><option value="BG">Bulgarien</option><option value="H">Ungarn</option>'
      + '<option value="I">Italien</option><option value="E">Spanien</option><option value="UA">Ukraine</option></datalist>'
      + '<div class="hinweis">Ort · Buchstaben · Zahlen – Bindestrich und Abstand entstehen automatisch.</div>'
      + '<div class="zeile" style="margin-top:6px;align-items:center"><div><select id="kz-art">'
      + '<option value="normal">Normal (Inland/Ausland)</option><option value="ausfuhr">Ausfuhrkennzeichen</option><option value="kurzzeit">Kurzzeitkennzeichen</option>'
      + '</select></div></div>'
      + '<div id="kz-warnungen"></div><div id="buchung-warnung"></div>'

      + '<div class="zeile"><div><label>Fahrzeug</label><select id="fahrzeug">'
      + ['PKW', 'LKW', 'Krad', 'Transporter', 'Anhänger', 'Sonstiges'].map(function (x) { return '<option>' + x + '</option>'; }).join('')
      + '</select></div><div><label>Tatzeit</label><input type="datetime-local" id="tatzeit"></div></div>'

      + '<label>Genauere Ortsangabe <small>(optional)</small></label>'
      + '<input id="tatort" placeholder="z. B. hinterer Parkplatz, Behindertenparkplatz">'

      + '<label>Fotos</label><div class="foto-slots">' + slotsHtml + '</div>'

      + '<label>Notiz</label><textarea id="notiz" placeholder="z. B. kein Parkschein sichtbar"></textarea>'

      + '<div id="speicher-hinweis"></div>'
      + '<button type="submit" class="knopf haupt" id="btn-drucken">Fall speichern &amp; Ticket drucken</button>'
      + '<button type="button" class="knopf orange" id="btn-weg" hidden>Fahrer weggefahren</button>'
      + (bestehend && !korrektur ? '<button type="button" class="knopf rot" id="btn-verwerfen">Fall verwerfen</button>' : '')
      + (!bestehend ? '<button type="button" class="knopf" id="btn-leeren" style="margin-top:16px">Formular leeren</button>' : '')
      + '</form>';

    // ---------- Zustand
    var gewObjekt = null, gewTb = null;
    var neueFotos = [];   // {art, blob, url, lage}
    var bestArten = {};
    bestFotos.forEach(function (f) { bestArten[f.art] = (bestArten[f.art] || 0) + 1; });

    // ---------- Objekt
    // Objektwahl in Schritten: Stadt antippen -> Strasse antippen (Liste sofort da, Tippen filtert)
    var gewStadt = null;
    var gewWahlArt = null;
    function objektSetzen(o, auto) {
      gewObjekt = o; gewWahlArt = o ? (auto ? 'gps' : 'manuell') : null;
      if (o) { gewStadt = adrTeile(o).ort; speicherSchreiben('pg-stadt', gewStadt); }
      $('obj-gewaehlt').innerHTML = o ? '<div class="gewaehlt">✓ ' + esc(adrTeile(o).strasse) + (o.name ? ' · ' + esc(o.name) : '')
        + '<br><small style="font-weight:400">' + esc(adrTeile(o).ort) + ' · Objekt ' + esc(o.kba) + (testObjekt(o) ? ' · TESTGELÄNDE' : '') + '</small>'
        + (auto ? '<br><small style="font-weight:400">automatisch nach Standort gewählt</small>' : '') + '</div>' : '';
      if (o) {
        speicherSchreiben('pg-objekt', String(o.kba));

      }
      wahlZeigen(); lageZeigen(); pruefen(); entwurfMerken();
    }
    // Zwei Felder: Stadt und Strasse – Vorschlaege erscheinen sofort beim Antippen und filtern ab dem ersten Buchstaben
    function wahlZeigen() {
      var box = $('obj-wahl'); if (!box) return;
      if (box.dataset.fertig) {   // Felder nur einmal aufbauen, danach nur Werte setzen
        $('obj-stadt').value = gewStadt || '';
        $('obj-such').value = gewObjekt ? adrTeile(gewObjekt).strasse : '';
        $('stadt-liste').style.display = 'none'; $('obj-liste').style.display = 'none';
        return;
      }
      box.dataset.fertig = '1';
      box.innerHTML = '<label class="feldname">Stadt</label>'
        + '<input id="obj-stadt" type="search" autocomplete="off" placeholder="Stadt – z. B. Be für Berlin">'
        + '<div class="strassen" id="stadt-liste" style="display:none"></div>'
        + '<label class="feldname">Straße</label>'
        + '<input id="obj-such" type="search" autocomplete="off" placeholder="Straße – z. B. Dro für Drontheimer">'
        + '<div class="strassen" id="obj-liste" style="display:none"></div>';
      $('obj-stadt').value = gewStadt || '';
      $('obj-such').value = gewObjekt ? adrTeile(gewObjekt).strasse : '';
      $('obj-stadt').addEventListener('focus', stadtListe);
      $('obj-stadt').addEventListener('input', function () {
        gewStadt = null;
        if (gewObjekt) { gewObjekt = null; $('obj-gewaehlt').innerHTML = ''; $('obj-such').value = ''; lageZeigen(); pruefen(); }
        stadtListe();
      });
      $('obj-such').addEventListener('focus', strassenListe);
      $('obj-such').addEventListener('input', function () {
        if (gewObjekt) { gewObjekt = null; $('obj-gewaehlt').innerHTML = ''; lageZeigen(); pruefen(); }
        strassenListe();
      });
    }
    function stadtListe() {
      var q = normText($('obj-stadt').value), box = $('stadt-liste');
      $('obj-liste').style.display = 'none';
      var namen = staedte();
      if (pos) {   // naechstgelegene Stadt zuerst
        var abst = {};
        objekte().forEach(function (o) { var l = lageZu(o), s = adrTeile(o).ort; if (l && (abst[s] == null || l.meter < abst[s])) abst[s] = l.meter; });
        namen.sort(function (a, b) { return (abst[a] != null ? abst[a] : 1e12) - (abst[b] != null ? abst[b] : 1e12) || a.localeCompare(b, 'de'); });
      }
      if (q) namen = namen.filter(function (s) { return wortAnfang(normText(s), q); });
      box.innerHTML = '';
      namen.forEach(function (s) {
        var row = document.createElement('div'), n = objekte().filter(function (o) { return adrTeile(o).ort === s; }).length;
        var t = objekte().some(function (o) { return adrTeile(o).ort === s && testObjekt(o); });
        row.innerHTML = '<b>' + esc(s) + '</b>' + (t ? ' <b style="color:var(--gelb,#c90)">· mit Testgelände</b>' : '') + '<small>' + n + (n === 1 ? ' Objekt' : ' Objekte') + '</small>';
        row.onclick = function () {
          gewStadt = s; speicherSchreiben('pg-stadt', s);
          $('obj-stadt').value = s; box.style.display = 'none';
          $('obj-such').value = ''; $('obj-such').focus(); strassenListe();
        };
        box.appendChild(row);
      });
      if (!namen.length) box.innerHTML = '<div class="leer">Keine Stadt mit „' + esc($('obj-stadt').value) + '“</div>';
      box.style.display = 'block';
    }
    function strassenListe() {
      var q = normText($('obj-such').value), box = $('obj-liste');
      $('stadt-liste').style.display = 'none';
      if (!gewStadt) {   // Stadt getippt, aber nicht angetippt: eindeutigen Treffer uebernehmen
        var t = normText($('obj-stadt').value), treffer = staedte().filter(function (s) { return wortAnfang(normText(s), t); });
        if (t && treffer.length === 1) { gewStadt = treffer[0]; $('obj-stadt').value = gewStadt; speicherSchreiben('pg-stadt', gewStadt); }
      }
      box.style.display = 'block';
      if (!gewStadt) { box.innerHTML = '<div class="leer">Bitte zuerst oben die Stadt auswählen</div>'; return; }
      var liste = objekte().filter(function (o) { return adrTeile(o).ort === gewStadt; });
      if (q) liste = liste.filter(function (o) {
        return wortAnfang(normText(adrTeile(o).strasse), q) || wortAnfang(normText(o.name || ''), q) || String(o.kba).indexOf(q) === 0;
      });
      liste.sort(function (a, b) {
        var la = lageZu(a), lb = lageZu(b);
        if (la && lb && (la.drin || lb.drin)) return la.meter - lb.meter;
        return adrTeile(a).strasse.localeCompare(adrTeile(b).strasse, 'de');
      });
      box.innerHTML = '';
      liste.forEach(function (o) {
        var row = document.createElement('div'), l = lageZu(o);
        row.innerHTML = '<b>' + esc(adrTeile(o).strasse) + '</b>' + (o.name ? ' · ' + esc(o.name) : '') + (testObjekt(o) ? ' <b style="color:var(--gelb,#c90)">· TESTGELÄNDE</b>' : '')
          + '<small>Objekt ' + esc(o.kba) + (l ? ' · ' + entf(l.meter) : '') + '</small>';
        row.onclick = function () { objektSetzen(o); box.style.display = 'none'; };
        box.appendChild(row);
      });
      if (!liste.length) box.innerHTML = '<div class="leer">Keine passende Straße in ' + esc(gewStadt) + '</div>';
    }
    function lageZeigen() {
      var el = $('obj-lage'); if (!el) return;
      if (!gewObjekt) { el.innerHTML = ''; return; }
      if (!gewObjekt.gps) { el.innerHTML = '<div class="hinweis">Für dieses Objekt ist kein GPS-Bereich hinterlegt – keine Standortprüfung.</div>'; return; }
      var l = lageZu(gewObjekt);
      if (!l) { el.innerHTML = '<div class="hinweis">Standort wird ermittelt … (GPS muss eingeschaltet sein)</div>'; return; }
      el.innerHTML = l.drin ? '<div class="hinweis" style="color:var(--gruen)">📍 im Objektbereich (' + entf(l.meter) + ')</div>'
        : testObjekt(gewObjekt) ? '<div class="warnung w-gelb">📍 Testgelände: Du bist ' + entf(l.meter) + ' entfernt – Erfassen trotzdem möglich, der Fall ist ein Testfall.</div>'
        : '<div class="warnung w-rot">📍 Du bist ' + entf(l.meter) + ' vom Objekt entfernt (Bereich ' + l.radius + ' m). Erfassen nur vor Ort möglich.</div>';
    }
    gewStadt = speicherLesen('pg-stadt');

    // ---------- Tatbestand
    function tbSetzen(t) {
      gewTb = t;
      $('tb-such').value = '';
      $('tb-liste').style.display = 'none';
      $('tb-gewaehlt').innerHTML = t ? '<div class="gewaehlt">✓ ' + esc(t.code) + ' · ' + esc(t.text) + (t.betrag != null ? ' (' + betragText(t.betrag) + ')' : '') + '</div>' : '';
      entwurfMerken();
    }
    function tbFilter() {
      var q = $('tb-such').value.trim().toLowerCase(), box = $('tb-liste');
      box.innerHTML = '';
      if (!q) { box.style.display = 'none'; return; }
      var exakt = katalog().filter(function (t) { return String(t.code).toLowerCase() === q; })[0];
      if (exakt && q.length >= 2) { tbSetzen(exakt); return; }
      var treffer = katalog().filter(function (t) { return (t.code + ' ' + t.text).toLowerCase().indexOf(q) >= 0; });
      treffer.slice(0, 40).forEach(function (t) {
        var row = document.createElement('div');
        row.innerHTML = '<b>' + esc(t.code) + '</b> · ' + esc(t.text) + (t.betrag != null ? ' <small>' + betragText(t.betrag) + '</small>' : '');
        row.onclick = function () { tbSetzen(t); };
        box.appendChild(row);
      });
      if (!treffer.length) box.innerHTML = '<div class="leer">Kein Treffer für „' + esc(q) + '"</div>';
      box.style.display = 'block';
    }
    $('tb-such').addEventListener('input', tbFilter);

    // ---------- Kennzeichen
    function kzBuild() {
      var o = $('kz-ort'), b = $('kz-bu'), z = $('kz-za');
      o.value = o.value.toUpperCase().replace(/[^A-ZÄÖÜ]/g, '');
      b.value = b.value.toUpperCase().replace(/[^A-ZÄÖÜ]/g, '');
      z.value = z.value.replace(/[^0-9]/g, '');
      if (o.value.length === 3 && document.activeElement === o) b.focus();
      if (b.value.length === 2 && document.activeElement === b) z.focus();
      var kz = o.value;
      if (b.value) kz += '-' + b.value;
      if (z.value) kz += (b.value ? ' ' : '-') + z.value;
      if ($('kz-suffix').value && z.value) kz += $('kz-suffix').value;
      return kz.trim();
    }
    // Pruefen schon waehrend der Eingabe (kurz verzoegert) – NICHT erst beim Verlassen des Feldes:
    // sonst verschiebt sich die Seite genau in dem Moment, in dem der MA auf den naechsten Knopf tippt.
    var pruefTimer = null;
    function pruefenBald() { clearTimeout(pruefTimer); pruefTimer = setTimeout(pruefen, 350); }

    /**
     * Buchungen (EasyPark, ParkArea, ...): offline gegen paket.buchungen, mit Netz zusaetzlich live
     * ueber Parkhub. Eine gueltige Buchung heisst in der Regel: KEIN Ticket. Parkhub prueft beim
     * Eingang ohnehin noch einmal nach (Buchungen, die erst nach dem Abgleich entstanden sind).
     */
    var ANBIETER = { easypark: 'EasyPark', parkarea: 'ParkArea' };
    var liveAnfrage = null, liveTimer = null;
    function buchungText(b) {
      return '🅿 Gültige ' + esc(ANBIETER[String(b.anbieter || '').toLowerCase()] || b.anbieter || '') + '-Buchung zur Tatzeit'
        + (b.bis ? ' (bis ' + esc(String(b.bis).replace('T', ' ').substr(0, 16)) + ')' : '') + ' – in der Regel KEIN Ticket schreiben.';
    }
    function buchungPruefen() {
      var box = $('buchung-warnung'); if (!box) return;
      var kz = kzBuild(), n = kzNorm(kz), tz = $('tatzeit').value || jetztLokal();
      var kba = gewObjekt ? String(gewObjekt.kba) : '';
      box.innerHTML = '';
      if (!kz || kz.length < 4) return;
      var offline = ((paket && paket.buchungen) || []).filter(function (b) {
        if (kzNorm(b.kennzeichen) !== n) return false;
        if (b.kba && kba && String(b.kba) !== kba) return false;
        var von = b.von ? String(b.von).replace(' ', 'T').substr(0, 16) : '', bis = b.bis ? String(b.bis).replace(' ', 'T').substr(0, 16) : '';
        return (!von || tz >= von) && (!bis || tz <= bis);
      });
      if (offline.length) { box.innerHTML = '<div class="warnung w-rot">' + buchungText(offline[0]) + '</div>'; return; }
      if (!status.online || typeof (app() || {}).buchungPruefen !== 'function') return;
      clearTimeout(liveTimer);
      liveTimer = setTimeout(function () {
        liveAnfrage = kz;
        pg('buchungPruefen', kz, kba, tz);
      }, 600);
    }
    window.parkguardBuchung = function (json) {
      var r; try { r = typeof json === 'string' ? JSON.parse(json) : json; } catch (e) { return; }
      var box = $('buchung-warnung');
      if (!box || !r || !r.ok || r.kennzeichen !== liveAnfrage || kzBuild() !== liveAnfrage) return;   // veraltete Antwort
      box.innerHTML = r.gueltig ? '<div class="warnung w-rot">' + buchungText(r) + '</div>' : '';
    };
    ['kz-ort', 'kz-bu', 'kz-za'].forEach(function (id) { $(id).addEventListener('input', function () { kzBuild(); entwurfMerken(); pruefenBald(); }); });
    $('tatzeit').addEventListener('change', pruefenBald);
    $('kz-suffix').addEventListener('change', function () { pruefen(); entwurfMerken(); });
    $('kz-land').addEventListener('input', function () { this.value = this.value.toUpperCase(); entwurfMerken(); });

    /** Pruefungen gegen die lokalen Daten: Whitelist, heute schon erfasst, Wiederholungstaeter. */
    function pruefen() {
      var kz = kzBuild(), box = $('kz-warnungen'), html = '';
      if (!kz || kz.length < 4) { box.innerHTML = ''; if ($('buchung-warnung')) $('buchung-warnung').innerHTML = ''; return; }
      var n = kzNorm(kz), tz = $('tatzeit').value || jetztLokal(), tag = tz.substr(0, 10);
      var kba = gewObjekt ? String(gewObjekt.kba) : null;

      var wl = ((paket && paket.whitelist) || []).filter(function (w) {
        if (kzNorm(w.kennzeichen) !== n) return false;
        if (w.kba && kba && String(w.kba) !== kba) return false;
        // von/bis duerfen Datum ("2026-12-06") oder Datum+Uhrzeit sein
        var von = w.von ? String(w.von).replace(' ', 'T').substr(0, 16) : '';
        var bis = w.bis ? String(w.bis).replace(' ', 'T').substr(0, 16) : '';
        if (von && (von.length <= 10 ? tag < von : tz < von)) return false;
        if (bis && (bis.length <= 10 ? tag > bis : tz > bis)) return false;
        return true;
      });
      if (wl.length) html += '<div class="warnung w-rot">⛔ Kennzeichen steht auf der Whitelist' + (wl[0].kba ? ' für ' + esc(wl[0].kba) : '')
        + (wl[0].bis ? ' (bis ' + esc(wl[0].bis) + ')' : '') + ' – in der Regel KEIN Ticket schreiben.</div>';

      var hist = (paket && paket.historie) || [];
      var lokal = (pg('verlauf').faelle || []).filter(function (f) {
        return f.id !== fallId && f.status !== 'storniert_vor_ort' && f.daten && kzNorm(f.daten.kennzeichen) === n;
      });
      var heuteHist = hist.filter(function (h) { return kzNorm(h.kennzeichen) === n && String(h.datum).substr(0, 10) === tag; });
      var heuteLokal = lokal.filter(function (f) { return String(f.daten.tatzeit || '').substr(0, 10) === tag; });
      if (heuteHist.length || heuteLokal.length) {
        var t = heuteLokal[0];
        html += '<div class="warnung w-gelb">⚠ Für dieses Kennzeichen gibt es heute schon einen Fall'
          + (t ? ': ' + esc(t.aktenzeichen || 'noch ohne Aktenzeichen') + ' · ' + esc(t.daten.tatbestand || '') + ' · ' + esc(String(t.daten.tatzeit || '').substr(11, 5)) + ' Uhr'
            : (heuteHist[0].kba ? ' (Objekt ' + esc(heuteHist[0].kba) + ')' : ''))
          + ' – bitte prüfen, ob ein neues Ticket wirklich nötig ist.</div>';
      }
      var grenze = new Date(); grenze.setDate(grenze.getDate() - 30);
      var gIso = grenze.getFullYear() + '-' + zwei(grenze.getMonth() + 1) + '-' + zwei(grenze.getDate());
      var tage = {};
      hist.forEach(function (h) { var dd = String(h.datum).substr(0, 10); if (kzNorm(h.kennzeichen) === n && dd >= gIso && dd !== tag) tage[dd] = 1; });
      lokal.forEach(function (f) { var dd = String(f.daten.tatzeit || '').substr(0, 10); if (dd >= gIso && dd !== tag) tage[dd] = 1; });
      var wd = Object.keys(tage).sort();
      if (wd.length) html += '<div class="warnung w-rot">🔁 Wiederholungstäter: in den letzten 30 Tagen schon an ' + wd.length + ' Tag' + (wd.length === 1 ? '' : 'en')
        + ' erfasst (zuletzt ' + wd[wd.length - 1].split('-').reverse().join('.') + ').</div>';
      box.innerHTML = html;
      buchungPruefen();
    }

    // ---------- Fotos
    function fotosZeigen() {
      FOTO_SLOTS.forEach(function (s) {
        var vs = $('vs-' + s.art); vs.innerHTML = '';
        bestFotos.filter(function (f) { return f.art === s.art; }).forEach(function (f) {
          var w = document.createElement('div'); w.className = 'bild';
          var v = pg('fotoVorschau', fallId, f.id);
          w.innerHTML = '<img alt="" src="' + (v && v.ok ? v.url : '') + '"><span class="art">gespeichert</span>';
          vs.appendChild(w);
        });
        neueFotos.forEach(function (f, i) {
          if (f.art !== s.art) return;
          var w = document.createElement('div'); w.className = 'bild';
          w.innerHTML = '<img alt="" src="' + f.url + '"><button type="button" class="x">×</button>';
          w.querySelector('.x').onclick = function () { URL.revokeObjectURL(f.url); neueFotos.splice(i, 1); fotosZeigen(); };
          vs.appendChild(w);
        });
        var anz = (bestArten[s.art] || 0) + neueFotos.filter(function (f) { return f.art === s.art; }).length;
        var slot = $('slot-' + s.art), pf = $('pf-' + s.art);
        var genug = anz >= (s.min || 1);
        slot.className = 'foto-slot' + (s.pflicht ? (genug ? ' ok' : ' fehlt') : (anz ? ' ok' : ''));
        pf.className = 'pflicht' + (genug ? ' ok' : '');
        pf.textContent = s.pflicht
          ? (genug ? '✓ ' + anz + ' Fotos' : anz + ' von mind. ' + s.min + ' Fotos')
          : (anz ? '✓ ' + anz + (anz === 1 ? ' Foto' : ' Fotos') : 'optional');
      });
      $('btn-weg').hidden = !(hatArt('kennzeichen') && hatArt('gesamt'));
    }
    function anzahlArt(art) { return (bestArten[art] || 0) + neueFotos.filter(function (f) { return f.art === art; }).length; }
    function hatArt(art) { return anzahlArt(art) > 0; }
    Array.prototype.forEach.call(inhalt.querySelectorAll('button.kamera'), function (b) {
      b.onclick = function () {
        var art = b.dataset.art, slot = FOTO_SLOTS.filter(function (s) { return s.art === art; })[0];
        kamera(slot.titel, function (blob) {
          neueFotos.push({ art: art, blob: blob, url: URL.createObjectURL(blob), lage: pos ? { lat: pos.lat, lon: pos.lon } : null, zeit: Date.now() });
          fotosZeigen();
        });
      };
    });

    // ---------- Entwurf (Felder, ohne Fotos) gegen Abstuerze sichern
    function entwurfMerken() {
      if (bestehend) return;
      speicherSchreiben('pg-entwurf', JSON.stringify(daten(true)));
    }
    ['fahrzeug', 'tatzeit', 'tatort', 'notiz', 'kz-art'].forEach(function (id) {
      $(id).addEventListener('change', entwurfMerken);
      $(id).addEventListener('input', entwurfMerken);
    });

    function daten(nurEntwurf) {
      var kz = kzBuild();
      var o = gewObjekt, t = gewTb, l = lageZu(o);
      var x = {
        kba: o ? String(o.kba) : '', objekt_name: o ? (o.name || '') : '',
        kennzeichen: kz, kennzeichen_anzeige: kz,
        kz_ort: $('kz-ort').value, kz_bu: $('kz-bu').value, kz_za: $('kz-za').value, kz_suffix: $('kz-suffix').value,
        land: ($('kz-land').value || 'D').toUpperCase(), kennzeichen_art: $('kz-art').value,
        fahrzeug: $('fahrzeug').value, tatzeit: $('tatzeit').value || jetztLokal(),
        tatort: tatortVon(o, $('tatort').value.trim()), tatort_zusatz: $('tatort').value.trim(), notiz: $('notiz').value.trim(),
        tatbestand: t ? String(t.code) : '', tatbestand_text: t ? t.text : '', betrag: t && t.betrag != null ? t.betrag : null
      };
      if (!nurEntwurf) {
        x.lat = pos ? pos.lat : null; x.lon = pos ? pos.lon : null; x.gps_genauigkeit_m = pos ? pos.genau : null;
        x.gps_abstand_m = l ? l.meter : null; x.gps_im_bereich = l ? l.drin : null;
        x.entfernung_m = l ? l.meter : null;
        x.standort = pos ? { lat: pos.lat, lon: pos.lon, genauigkeit_m: pos.genau } : null;
        x.objekt_wahl = gewWahlArt === 'gps' ? 'gps_bestaetigt' : (gewWahlArt || (d && d.objekt_wahl) || 'manuell');
        x.objekt_ohne_gps = o ? !o.gps : null;
        if (testObjekt(o)) x.testfall = true;
        x.geraet = (navigator.userAgent || '').slice(0, 120);
        if (d) { // Felder aus dem bestehenden Fall erhalten, die das Formular nicht kennt
          Object.keys(d).forEach(function (k) { if (!(k in x)) x[k] = d[k]; });
        }
      }
      return x;
    }

    // ---------- Werte vorbelegen
    $('tatzeit').value = (v && v.tatzeit) || jetztLokal();
    $('kz-ort').value = v.kz_ort || ''; $('kz-bu').value = v.kz_bu || ''; $('kz-za').value = v.kz_za || '';
    $('kz-suffix').value = v.kz_suffix || ''; $('kz-land').value = v.land || 'D'; $('kz-art').value = v.kennzeichen_art || 'normal';
    if (d && !d.kz_ort && d.kennzeichen) {   // aelterer Fall ohne Einzelteile: Kennzeichen zerlegen
      var teile = String(d.kennzeichen).split('-'), rest = (teile.slice(1).join('-') || '').trim().split(/\s+/);
      $('kz-ort').value = teile[0] || ''; $('kz-bu').value = rest.length > 1 ? rest[0] : ''; $('kz-za').value = rest.length > 1 ? rest.slice(1).join('') : (rest[0] || '');
    }
    if (v.fahrzeug) $('fahrzeug').value = v.fahrzeug;
    $('notiz').value = v.notiz || '';
    var ob = objektZu(v.kba || (!bestehend ? letztesObjekt : null));
    if (ob) objektSetzen(ob); else wahlZeigen();
    $('tatort').value = v.tatort_zusatz || '';
    if (v.tatbestand) tbSetzen(tatbestandZu(v.tatbestand) || { code: v.tatbestand, text: v.tatbestand_text || '', betrag: v.betrag });
    fotosZeigen(); pruefen();

    // GPS: Objekt automatisch waehlen, wenn noch keins gewaehlt ist und wir in einem Objektbereich stehen
    window.PG_erfassung = {
      gpsNeu: function () {
        if (!$('obj-lage')) return;
        if (!gewObjekt && objekte().length) {
          var naechstes = null;
          objekte().forEach(function (o) { var l = lageZu(o); if (l && l.drin && (!naechstes || l.meter < naechstes.l.meter)) naechstes = { o: o, l: l }; });
          if (naechstes) objektSetzen(naechstes.o, true);
        }
        lageZeigen();
      }
    };
    window.PG_erfassung.gpsNeu();

    // ---------- Speichern
    function pflichtPruefen() {
      var f = [];
      if (!gewObjekt) f.push('Objekt');
      if (!gewTb) f.push('Tatbestand');
      var kz = kzBuild(); if (!kz || kz.length < 4) f.push('Kennzeichen');
      if (gewObjekt && !tatortVon(gewObjekt, '')) f.push('Tatort (Objekt ohne Adresse – bitte Büro informieren)');
      if (anzahlArt('kennzeichen') < 2) f.push('Fotos Kennzeichen vorne und hinten (mind. 2, vorhanden ' + anzahlArt('kennzeichen') + ')');
      if (anzahlArt('gesamt') < 3) f.push('Fotos Gesamtansicht (mind. 3, vorhanden ' + anzahlArt('gesamt') + ')');
      return f;
    }

    /** Legt den Fall an bzw. aktualisiert ihn und speichert alle neuen Fotos. Liefert die Fall-ID. */
    function sichern() {
      var x = daten(false), id = fallId, r;
      if (id) {
        r = pg('fallAktualisieren', id, JSON.stringify(x));
        if (!r || !r.ok) return Promise.reject(new Error((r && r.fehler) || 'Speichern fehlgeschlagen'));
      } else {
        r = pg('fallAnlegen', JSON.stringify(x));
        if (!r || !r.ok) return Promise.reject(new Error((r && r.fehler) || 'Speichern fehlgeschlagen'));
        id = r.id;
      }
      var kette = Promise.resolve();
      neueFotos.slice().forEach(function (f) {
        kette = kette.then(function () { return fotoAblegen(id, f.art, f.blob, f.lage); })
          .then(function () { neueFotos.splice(neueFotos.indexOf(f), 1); URL.revokeObjectURL(f.url); });
      });
      return kette.then(function () {
        speicherSchreiben('pg-entwurf', null);
        fallId = id;   // falls ein Foto scheitert, wird beim erneuten Speichern nicht doppelt angelegt
        return id;
      });
    }

    function sperrePruefen() {
      if (!bestehend && status.paket_da && status.erfassung_erlaubt === false) {
        melde('Seit über 24 Stunden kein Abgleich – bitte erst ins WLAN.', 'fehler'); return true;
      }
      return false;
    }
    /** Erfassen nur vor Ort: Objekt mit GPS-Bereich -> Standort muss bekannt und im Bereich sein (ausser Testmodus). */
    function standortSperre() {
      if (bestehend || !gewObjekt || testObjekt(gewObjekt) || !gewObjekt.gps) return false;
      var l = lageZu(gewObjekt);
      if (!l) { melde('Kein GPS-Standort – Erfassen nur vor Ort möglich. Bitte GPS einschalten und kurz warten.', 'fehler'); return true; }
      if (!l.drin) { melde('Du bist ' + entf(l.meter) + ' vom Objekt entfernt – Erfassen nur vor Ort möglich.', 'fehler'); return true; }
      return false;
    }

    $('f').addEventListener('submit', function (ev) {
      ev.preventDefault();
      if (sperrePruefen()) return;
      if (standortSperre()) return;
      var fehlt = pflichtPruefen();
      if (fehlt.length) { melde('Es fehlt: ' + fehlt.join(', '), 'fehler'); return; }
      var l = lageZu(gewObjekt);

      if ($('kz-warnungen').querySelector('.w-rot') && /Whitelist/.test($('kz-warnungen').textContent)
        && !confirm('Das Kennzeichen steht auf der Whitelist. Wirklich ein Ticket drucken?')) return;
      if ($('buchung-warnung').textContent && !confirm('Für das Kennzeichen gibt es eine gültige Buchung. Wirklich ein Ticket drucken?')) return;
      var btn = $('btn-drucken'); btn.disabled = true; btn.textContent = 'Speichere …';
      sichern().then(function (id) {
        var r = pg('ticketDrucken', id);
        if (!r || !r.ok) { melde((r && r.fehler) || 'Druck nicht gestartet', 'fehler'); }
        else melde('Ticket ' + r.kassenzeichen + ' wird gedruckt …', 'ok');
        location.hash = '#fall/' + id;
      }).catch(function (e) {
        btn.disabled = false; btn.textContent = 'Fall speichern & Ticket drucken';
        melde(e.message, 'fehler');
      });
    });

    $('btn-weg').onclick = function () {
      if (sperrePruefen()) return;
      if (standortSperre()) return;
      // Fahrer faehrt weg: dann reicht je ein Foto Kennzeichen/Gesamt (es bleibt keine Zeit fuer alle)
      var fehlt = pflichtPruefen().filter(function (x) { return x.indexOf('Fotos ') !== 0; });
      if (fehlt.length) { melde('Es fehlt: ' + fehlt.join(', '), 'fehler'); return; }
      sichern().then(function (id) {
        location.hash = '#fall/' + id;
        setTimeout(function () { weggefahrenDialog(id, 'waehrend_erfassung'); }, 50);
      }).catch(function (e) { melde(e.message, 'fehler'); });
    };
    if ($('btn-verwerfen')) $('btn-verwerfen').onclick = function () {
      if (!confirm('Diesen noch nicht gedruckten Fall verwerfen? Die Fotos werden gelöscht.')) return;
      var r = pg('fallVerwerfen', fallId);
      if (r && r.ok) { melde('Fall verworfen.', 'ok'); location.hash = '#faelle'; } else melde((r && r.fehler) || 'Fehler', 'fehler');
    };
    if ($('btn-leeren')) $('btn-leeren').onclick = function () {
      if (neueFotos.length && !confirm('Formular und ' + neueFotos.length + ' Foto(s) verwerfen?')) return;
      speicherSchreiben('pg-entwurf', null);
      neueFotos = [];
      ansichtErfassen(null);
    };

    // Ungespeicherte Fotos nicht still verlieren
    window.PG_verlassen = function () {
      return !neueFotos.length || confirm(neueFotos.length + ' Foto(s) sind noch nicht gespeichert. Trotzdem verlassen?');
    };
  }

  // ------------------------------------------------------------------ Ansicht: Fall
  function ansichtFall(id) {
    var r = pg('fall', id);
    if (!r || !r.ok || !r.fall) {
      inhalt.innerHTML = '<p>Dieser Fall ist nicht mehr auf dem Gerät (bereits übertragen).</p><a class="knopf" href="#verlauf">Zum Verlauf</a>';
      return;
    }
    var f = r.fall, fotos = r.fotos || [], d = f.daten || {};
    var arten = {}; fotos.forEach(function (p) { arten[p.art] = (arten[p.art] || 0) + 1; });
    var o = objektZu(d.kba);
    var tb = tatbestandZu(d.tatbestand);

    var html = '<p class="klein"><a href="#faelle">← Meine Fälle</a> · <a href="#erfassen">+ Fall aufnehmen</a></p>'
      + '<div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">'
      + '<span class="kz-schild">' + esc(d.kennzeichen_anzeige || d.kennzeichen || '–') + '</span>'
      + '<span>' + statusChip(f) + '</span></div>'
      + '<div class="fz">'
      + '<b>Aktenzeichen</b><div class="zahlen">' + esc(f.aktenzeichen || 'wird beim Druck vergeben') + '</div>'
      + (f.kassenzeichen ? '<b>Kassenzeichen</b><div class="zahlen"><b>' + esc(f.kassenzeichen) + '</b></div>' : '')
      + '<b>Objekt</b><div>' + esc(d.kba || '') + (o || d.objekt_name ? ' · ' + esc((o && o.name) || d.objekt_name) : '') + '</div>'
      + '<b>Tatzeit</b><div>' + esc(tatzeitText(d.tatzeit)) + '</div>'
      + '<b>Tatbestand</b><div>' + esc(d.tatbestand || '') + ' · ' + esc((tb && tb.text) || d.tatbestand_text || '') + (d.betrag != null ? ' (' + betragText(d.betrag) + ')' : '') + '</div>'
      + '<b>Kennzeichen</b><div>' + esc(d.kennzeichen || '') + ' <span class="leise">' + esc(d.land || 'D') + '</span>'
      + (d.kennzeichen_art && d.kennzeichen_art !== 'normal' ? ' <span class="leise">· ' + (d.kennzeichen_art === 'ausfuhr' ? 'Ausfuhr' : 'Kurzzeit') + '</span>' : '') + '</div>'
      + '<b>Fahrzeug</b><div>' + esc(d.fahrzeug || '–') + '</div>'
      + '<b>Tatort</b><div>' + esc(d.tatort || '–') + (d.gps_im_bereich === false ? ' <span class="chip gelb">außerhalb GPS-Bereich</span>' : '') + '</div>'
      + (d.notiz ? '<b>Notiz</b><div>' + esc(d.notiz) + '</div>' : '')
      + (d.weggefahren ? '<b>Weggefahren</b><div>' + esc({ waehrend_erfassung: 'während der Erfassung', waehrend_druck: 'während des Drucks', ticket_nicht_angenommen: 'Ticket nicht angenommen' }[d.weggefahren_grund] || 'ja')
        + (d.weggefahren_im_zeitfenster === false ? ' <span class="chip gelb">nach ' + esc(d.weggefahren_minuten) + ' Min.</span>' : '') + '</div>' : '')
      + (f.letzter_fehler ? '<b>Übertragung</b><div style="color:var(--rot)">' + esc(f.letzter_fehler) + '</div>' : '')
      + '</div>'
      + '<div class="vorschau" id="fall-fotos"></div>';

    // ---- Schritte je Status
    var schritte = '';
    if (f.status === 'in_arbeit' && !d.weggefahren) {
      schritte += '<button type="button" class="knopf haupt" id="a-drucken">🖨 Ticket drucken</button>'
        + '<div class="knopfreihe"><a class="knopf" href="#erfassen/' + esc(f.id) + '">Bearbeiten</a>'
        + ((arten.kennzeichen && arten.gesamt) ? '<button type="button" class="knopf orange" id="a-weg">Fahrer weggefahren</button>' : '') + '</div>'
        + (f.korrektur_von ? '' : '<button type="button" class="knopf rot" id="a-verwerfen">Fall verwerfen</button>');
    } else if (d.weggefahren && (f.status === 'in_arbeit' || f.status === 'gedruckt')) {
      schritte += '<div class="schritt"><h2>Foto der leeren Stelle <span class="chip ' + (arten.leere_stelle ? 'gruen">✓ vorhanden' : 'rot">Pflicht') + '</span></h2>'
        + '<div class="hinweis">Am selben Ort wie die Fahrzeugfotos aufnehmen.</div>'
        + '<button type="button" class="knopf grau" id="a-leer">📷 Leere Stelle fotografieren</button></div>'
        + '<button type="button" class="knopf haupt" id="a-abschliessen"' + (arten.leere_stelle ? '' : ' disabled') + '>Fall abschließen (Postbearbeitung)</button>';
    } else if (f.status === 'gedruckt') {
      schritte += '<div class="schritt"><h2>Ticketfoto am Scheibenwischer <span class="chip ' + (arten.ticket ? 'gruen">✓ vorhanden' : 'rot">Pflicht') + '</span></h2>'
        + '<button type="button" class="knopf grau" id="a-ticketfoto">📷 Ticket am Fahrzeug fotografieren</button></div>'
        + '<button type="button" class="knopf haupt" id="a-abschliessen"' + (arten.ticket ? '' : ' disabled') + '>Fall abschließen</button>'
        + '<div class="knopfreihe"><button type="button" class="knopf" id="a-nachdruck">🖨 Nachdrucken</button>'
        + '<button type="button" class="knopf orange" id="a-weg">Fahrer weggefahren</button></div>'
        + '<button type="button" class="knopf rot" id="a-korrektur">Korrigieren (Kennzeichen/Adresse falsch)</button>';
    } else if (f.status === 'abgeschlossen') {
      schritte += '<div class="warnung w-blau">Fall ist abgeschlossen und wird automatisch übertragen, sobald Netz da ist.</div>'
        + (d.weggefahren ? '' : '<button type="button" class="knopf" id="a-nachdruck">🖨 Nachdrucken</button>')
        + '<button type="button" class="knopf rot" id="a-korrektur">Korrigieren (Kennzeichen/Adresse falsch)</button>';
    } else if (f.status === 'storniert_vor_ort') {
      var sv = d.storno_vor_ort || {};
      schritte += '<div class="warnung w-gelb">Vor Ort storniert (' + (sv.grund === 'adresse' ? 'Adresse/Tatort falsch' : 'Kennzeichen falsch') + '): '
        + esc(sv.begruendung || '') + '</div>'
        + (f.ersetzt_durch ? '<a class="knopf" href="#fall/' + esc(f.ersetzt_durch) + '">Zur Neuerfassung</a>' : '');
    } else if (f.status === 'uebertragen') {
      schritte += '<div class="warnung w-gruen">Fall ist bei Parkhub. Die Fotos in voller Größe folgen automatisch im WLAN.</div>';
    }
    if (f.korrektur_von) schritte += '<a class="knopf" href="#fall/' + esc(f.korrektur_von) + '" style="margin-top:14px">Ursprünglicher (stornierter) Fall</a>';
    schritte += '<a class="knopf haupt" href="#erfassen" style="margin-top:18px">+ Nächsten Fall aufnehmen</a>';

    inhalt.innerHTML = html + '<div class="abschnitt">' + schritte + '</div>';

    // Fotos
    var fs = $('fall-fotos');
    fotos.forEach(function (p) {
      var v = pg('fotoVorschau', f.id, p.id), w = document.createElement('div');
      w.className = 'bild';
      w.innerHTML = '<img alt="" src="' + (v && v.ok ? v.url : '') + '"><span class="art">' + esc({ kennzeichen: 'Kennz.', gesamt: 'Gesamt', schild: 'Schild', ticket: 'Ticket', leere_stelle: 'leer' }[p.art] || p.art) + '</span>';
      fs.appendChild(w);
    });

    function knopf(id, fn) { var b = $(id); if (b) b.onclick = fn; }
    function drucken() {
      var r2 = pg('ticketDrucken', f.id);
      if (!r2 || !r2.ok) melde((r2 && r2.fehler) || 'Druck nicht gestartet', 'fehler');
      else { melde('Ticket ' + r2.kassenzeichen + ' wird gedruckt …', 'ok'); ansichtFall(f.id); }
    }
    knopf('a-drucken', function () {
      if (status.paket_da && status.erfassung_erlaubt === false && !f.aktenzeichen) { melde('Seit über 24 Stunden kein Abgleich – bitte erst ins WLAN.', 'fehler'); return; }
      drucken();
    });
    knopf('a-nachdruck', drucken);
    knopf('a-verwerfen', function () {
      if (!confirm('Diesen noch nicht gedruckten Fall verwerfen? Die Fotos werden gelöscht.')) return;
      var r2 = pg('fallVerwerfen', f.id);
      if (r2 && r2.ok) { melde('Fall verworfen.', 'ok'); location.hash = '#faelle'; } else melde((r2 && r2.fehler) || 'Fehler', 'fehler');
    });
    knopf('a-weg', function () { weggefahrenDialog(f.id, f.status === 'gedruckt' ? 'waehrend_druck' : 'waehrend_erfassung'); });
    function fotoSerie(art, titel) {
      var offen = 0, fertig = false;
      function vielleichtNeu() { if (fertig && !offen) { statusAktualisieren(); ansichtFall(f.id); } }
      kamera(titel, function (blob) {
        offen++;
        fotoAblegen(f.id, art, blob).then(function () { offen--; vielleichtNeu(); })
          .catch(function (e) { offen--; melde(e.message, 'fehler'); vielleichtNeu(); });
      }, function () { fertig = true; vielleichtNeu(); });
    }
    knopf('a-ticketfoto', function () { fotoSerie('ticket', 'Ticket am Scheibenwischer'); });
    knopf('a-leer', function () { fotoSerie('leere_stelle', 'Leere Stelle'); });
    knopf('a-abschliessen', function () {
      var r2 = pg('fallAbschliessen', f.id);
      if (r2 && r2.ok) { melde('Fall abgeschlossen – wird übertragen.', 'ok'); statusAktualisieren(); ansichtFall(f.id); }
      else melde((r2 && r2.fehler) || 'Abschließen nicht möglich', 'fehler');
    });
    knopf('a-korrektur', function () { korrekturDialog(f); });
  }

  /** Antwort der App nach dem Bluetooth-Druck. */
  window.parkflowDruckFertig = function (ok, text) {
    if (ok) melde('Ticket gedruckt – jetzt das Ticket am Fahrzeug fotografieren.', 'ok');
    else melde('Druck fehlgeschlagen: ' + (text || '') + ' – Drucker an? Bluetooth an? Dann „Nachdrucken".', 'fehler');
    var m = /^#fall\/(.+)$/.exec(location.hash);
    if (m) ansichtFall(decodeURIComponent(m[1]));
  };

  function weggefahrenDialog(id, vorschlag) {
    var gruende = [
      ['waehrend_erfassung', 'Weggefahren während der Erfassung'],
      ['waehrend_druck', 'Weggefahren während des Drucks'],
      ['ticket_nicht_angenommen', 'Fahrer hat das Ticket nicht angenommen']
    ];
    dialog('<h2>Fahrer weggefahren</h2><p class="leise">Der Fall geht ohne Ticket in die Postbearbeitung. Danach ist ein Foto der leeren Stelle Pflicht.</p>'
      + gruende.map(function (g) {
        return '<label class="wahl"><input type="radio" name="wg" value="' + g[0] + '"' + (g[0] === vorschlag ? ' checked' : '') + '> ' + g[1] + '</label>';
      }).join('')
      + '<button type="button" class="knopf orange" id="wg-ok">Bestätigen &amp; leere Stelle fotografieren</button>'
      + '<button type="button" class="knopf" id="wg-ab">Abbrechen</button>', function (hg, zu) {
        hg.querySelector('#wg-ab').onclick = zu;
        hg.querySelector('#wg-ok').onclick = function () {
          var g = hg.querySelector('input[name=wg]:checked');
          if (!g) { melde('Bitte einen Grund wählen.', 'fehler'); return; }
          var r = pg('fallWeggefahren', id, g.value);
          if (!r || !r.ok) { melde((r && r.fehler) || 'Fehler', 'fehler'); return; }
          zu();
          if (r.im_zeitfenster === false) melde('Hinweis: ' + r.minuten + ' Min. seit dem letzten Fahrzeugfoto – wird in Parkhub vermerkt.', 'fehler');
          ansichtFall(id);
          var b = $('a-leer'); if (b) b.click();
        };
      });
  }

  function korrekturDialog(f) {
    dialog('<h2>Korrektur vor Ort</h2>'
      + '<p class="leise">Nur bei falschem Kennzeichen oder falscher Adresse. Der Fall ' + esc(f.aktenzeichen || '') + ' wird storniert (und trotzdem übertragen), '
      + 'die Angaben werden in einen neuen Fall übernommen. Dort korrigieren, neu fotografieren und ein neues Ticket drucken.</p>'
      + '<label class="wahl"><input type="radio" name="kg" value="kennzeichen"> Kennzeichen falsch</label>'
      + '<label class="wahl"><input type="radio" name="kg" value="adresse"> Adresse / Tatort falsch</label>'
      + '<label class="feldname">Begründung (Pflicht)</label><textarea id="kg-text" placeholder="z. B. Zahlendreher beim Kennzeichen"></textarea>'
      + '<button type="button" class="knopf rot" id="kg-ok">Stornieren &amp; neu erfassen</button>'
      + '<button type="button" class="knopf" id="kg-ab">Abbrechen</button>', function (hg, zu) {
        hg.querySelector('#kg-ab').onclick = zu;
        hg.querySelector('#kg-ok').onclick = function () {
          var g = hg.querySelector('input[name=kg]:checked'), t = hg.querySelector('#kg-text').value.trim();
          if (!g) { melde('Bitte den Grund wählen.', 'fehler'); return; }
          if (t.length < 5) { melde('Bitte eine kurze Begründung schreiben.', 'fehler'); return; }
          var r = pg('fallKorrigieren', f.id, g.value, t);
          if (!r || !r.ok) { melde((r && r.fehler) || 'Korrektur nicht möglich', 'fehler'); return; }
          zu(); statusAktualisieren();
          melde('Fall storniert – bitte jetzt neu erfassen.', 'ok');
          location.hash = '#erfassen/' + r.neuer_fall;
        };
      });
  }

  // ------------------------------------------------------------------ Ansicht: Meine Faelle (nur offene)
  function fallKarte(f) {
    var d = f.daten || {};
    var tb = tatbestandZu(d.tatbestand);
    return '<div class="fallkarte st-' + esc(f.status) + '"><a class="fk-body" href="#fall/' + esc(f.id) + '">'
      + '<div class="fk-kopf"><span class="fk-kz">' + esc(d.kennzeichen_anzeige || d.kennzeichen || '–') + '</span><span class="fk-chips">' + statusChip(f) + '</span></div>'
      + '<div class="fk-datum">' + esc(tatzeitText(d.tatzeit)) + ' · ' + esc(d.land || 'D') + '</div>'
      + '<div class="fk-grid">'
      + '<div class="fk-feld"><span>Objekt</span><b>' + esc(d.kba || '–') + '</b></div>'
      + '<div class="fk-feld"><span>Tatbestand</span><b>' + esc(d.tatbestand || '–') + (d.betrag != null ? ' (' + betragText(d.betrag) + ')' : (tb && tb.betrag != null ? ' (' + betragText(tb.betrag) + ')' : '')) + '</b></div>'
      + '<div class="fk-feld"><span>Kassenzeichen</span><b class="zahlen">' + esc(f.kassenzeichen || '—') + '</b></div>'
      + '<div class="fk-feld"><span>Fahrzeug</span><b>' + esc(d.fahrzeug || '—') + '</b></div>'
      + '<div class="fk-feld fk-breit"><span>Tatort</span><b>' + esc(d.tatort || 'ohne Tatort') + '</b></div>'
      + '</div></a></div>';
  }

  function ansichtFaelle() {
    var r = pg('meineFaelle');
    var liste = (r && r.ok && r.faelle) || [];
    var html = '<div style="display:flex;justify-content:space-between;align-items:center;gap:8px">'
      + '<h1>Meine Fälle</h1><a class="knopf haupt" href="#erfassen" style="width:auto;margin:0;padding:11px 14px">+ Neuer Fall</a></div>'
      + '<p class="leise klein">Nur Fälle, die noch auf dem Gerät sind. Übertragene Fälle stehen im Verlauf.</p>';
    if (!liste.length) html += '<p class="leise">Keine offenen Fälle – alles übertragen.</p>';
    // Erst was der MA noch tun muss, dann was nur auf die Uebertragung wartet
    var rang = { in_arbeit: 0, gedruckt: 1, abgeschlossen: 2, storniert_vor_ort: 3, uebertragen: 4 };
    liste.sort(function (a, b) { return (rang[a.status] - rang[b.status]) || (b.erstellt - a.erstellt); });
    html += liste.map(fallKarte).join('');
    if (status.wartend && status.online) html += '<button type="button" class="knopf grau" onclick="PG.jetztUebertragen()">Jetzt übertragen</button>';
    inhalt.innerHTML = html;
  }

  // ------------------------------------------------------------------ Ansicht: Verlauf (alles)
  function ansichtVerlauf() {
    var r = pg('verlauf');
    var liste = (r && r.ok && r.faelle) || [];
    var html = '<h1>Verlauf</h1><p class="leise klein">Alle Fälle dieses Geräts der letzten 60 Tage.</p>';
    if (!liste.length) html += '<p class="leise">Noch keine Fälle.</p>';
    var tag = null;
    liste.forEach(function (f) {
      var d = f.daten || {}, t = String(d.tatzeit || '').substr(0, 10) || heuteIso();
      if (t !== tag) {
        tag = t;
        var anz = liste.filter(function (x) { return String((x.daten || {}).tatzeit || '').substr(0, 10) === t; }).length;
        html += '<div class="tag-kopf">' + (t === heuteIso() ? 'Heute' : t.split('-').reverse().join('.')) + ' · ' + anz + '</div>';
      }
      var inner = '<div><b>' + esc(d.kennzeichen_anzeige || d.kennzeichen || '–') + '</b></div>'
        + '<div class="mitte"><div>' + esc(String(d.tatzeit || '').substr(11, 5)) + ' · ' + esc(d.kba || '') + ' · TB ' + esc(d.tatbestand || '') + '</div>'
        + '<div class="zahlen">' + esc(f.kassenzeichen || 'ohne Nummer') + '</div></div>'
        + '<div>' + statusChip(f) + '</div>';
      html += f.geloescht ? '<div class="vl-zeile">' + inner + '</div>' : '<a class="vl-zeile" href="#fall/' + esc(f.id) + '">' + inner + '</a>';
    });
    inhalt.innerHTML = html;
  }

  // ------------------------------------------------------------------ Ansicht: Einrichtung
  function ansichtEinrichtung() {
    var eingerichtet = !!pg('eingerichtet');
    var pf = window.Parkflow, drucker = '';
    try { drucker = pf && pf.druckerName ? pf.druckerName() : ''; } catch (e) { }
    var html = '<h1>Einstellungen</h1>'
      + '<div class="fz">'
      + '<b>Gerät</b><div>' + (eingerichtet ? '<span class="chip gruen">eingerichtet</span>' : '<span class="chip rot">nicht eingerichtet</span>') + '</div>'
      + '<b>Mitarbeiter</b><div>' + esc(status.ma_nr || '–') + '</div>'
      + '<b>Schichtpaket</b><div>' + (paket ? objekte().length + ' Objekte · ' + katalog().length + ' Tatbestände · ' + ((paket.whitelist || []).length) + ' Whitelist-Einträge' : 'keins') + '</div>'
      + '<b>Letzte Übertragung</b><div>' + (status.letzte_uebertragung ? datum(status.letzte_uebertragung) + ' ' + uhr(status.letzte_uebertragung) : '–') + '</div>'
      + '<b>Drucker</b><div>' + esc(drucker || 'keiner gekoppelt') + '</div>'
      + '<b>App</b><div>Parkguard ' + esc((pf && pf.version) ? pf.version() : '') + '</div>'
      + '</div>'
      + '<button type="button" class="knopf" id="e-paket"' + (eingerichtet ? '' : ' disabled') + '>Daten laden (Netz nötig, startet keine Schicht)</button>'
      + '<button type="button" class="knopf" id="e-test"' + (pf && pf.testdruck ? '' : ' disabled') + '>🖨 Testdruck</button>';
    html += '<div class="abschnitt"><h2>App-Update</h2><p class="leise klein" id="e-update-info"></p>'
      + '<button type="button" class="knopf" id="e-update">Nach Update suchen</button></div>';
    // Einrichtung per Einmal-Code (QR-Code aus Parkhub oder 6 Ziffern)
    var q = {};
    (location.hash.split('?')[1] || '').split('&').forEach(function (t) {
      var i = t.indexOf('='); if (i > 0) q[t.substr(0, i)] = decodeURIComponent(t.substr(i + 1));
    });
    // Vorgabe: EPM-Parkhub. Bei Kopplung per QR-Code kommt die Adresse aus dem Code.
    var PARKHUB_STANDARD = 'https://parkflow.parkarea-solutions.de:18443';
    var server = q.server || speicherLesen('pg-server') || PARKHUB_STANDARD;
    html += '<div class="abschnitt"><h2>' + (eingerichtet ? 'Gerät neu koppeln' : 'Gerät koppeln') + '</h2>'
      + '<p class="leise klein">In Parkhub unter <b>Geräte</b> ein Gerät anlegen. Den QR-Code mit der Handy-Kamera scannen – oder hier den 6-stelligen Code eintippen. Der Code gilt einmal und nur kurz.</p>'
      + '<label class="feldname">Einrichtungs-Code</label><input id="e-code" inputmode="numeric" autocomplete="one-time-code" maxlength="12" placeholder="z. B. 482915" style="font-size:24px;letter-spacing:4px;text-align:center" value="' + esc(q.code || '') + '">'
      + '<label class="feldname">Parkhub-Adresse</label><input id="e-server" type="url" autocomplete="off" placeholder="https://…" value="' + esc(server) + '">'
      + '<button type="button" class="knopf haupt" id="e-koppeln">Koppeln</button>'
      + '<div id="e-koppel-info"></div></div>';
    html += '<details class="abschnitt"><summary class="leise">Mit Geräte-Schlüssel einrichten (Ausnahme)</summary>'
      + '<label class="feldname">Geräte-Schlüssel</label><input id="e-token" type="password" autocomplete="off" placeholder="' + (eingerichtet ? 'unverändert lassen' : 'Schlüssel eingeben') + '">'
      + '<label class="feldname">Parkhub-Adresse</label><input id="e-url" type="url" placeholder="https://…" autocomplete="off" value="' + esc(server) + '">'
      + '<button type="button" class="knopf grau" id="e-speichern">Speichern</button></details>';
    inhalt.innerHTML = html;
    function koppeln() {
      var c = $('e-code').value.replace(/\s+/g, ''), srv = $('e-server').value.trim();
      if (c.length < 6) { melde('Bitte den Code aus Parkhub eingeben.', 'fehler'); return; }
      if (!/^https?:\/\//.test(srv)) { melde('Bitte die Parkhub-Adresse angeben (beginnt mit http:// oder https://).', 'fehler'); return; }
      speicherSchreiben('pg-server', srv);
      $('e-koppeln').disabled = true; $('e-koppeln').textContent = 'Kopple …';
      $('e-koppel-info').innerHTML = '';
      pg('geraetKoppeln', srv, c);
    }
    window.parkguardGekoppelt = function (json) {
      var r; try { r = typeof json === 'string' ? JSON.parse(json) : json; } catch (e) { r = { ok: false, fehler: 'Antwort unlesbar' }; }
      var b = $('e-koppeln'); if (b) { b.disabled = false; b.textContent = 'Koppeln'; }
      if (r && r.ok) {
        paketLaden();
        melde('Gerät eingerichtet' + (r.ma_nr ? ' – MA ' + r.ma_nr : '') + '.'
          + (r.paket_geladen ? ' Daten geladen.' : ' Daten konnten noch nicht geladen werden – später „Daten laden".'), r.paket_geladen ? 'ok' : 'fehler');
        statusAktualisieren();
        history.replaceState(null, '', '#erfassen'); ansicht();
      } else {
        var i = $('e-koppel-info'); if (i) i.innerHTML = '<div class="warnung w-rot">' + esc((r && r.fehler) || 'Koppeln fehlgeschlagen') + '</div>';
      }
    };
    $('e-koppeln').onclick = koppeln;
    if (q.code && server) setTimeout(koppeln, 300);   // aus dem QR-Code: direkt einlösen
    $('e-paket').onclick = paketAktualisieren;
    $('e-update').onclick = function () {
      var s = upd.stand;
      if (s && s.ok && s.neu) updateInstallieren();
      else { $('e-update-info').textContent = 'Suche …'; updatePruefen(); }
    };
    updateAnzeigen();
    $('e-test').onclick = function () { try { pf.testdruck(); melde('Testdruck gesendet …', 'ok'); } catch (e) { melde('Testdruck nicht möglich', 'fehler'); } };
    $('e-speichern').onclick = function () {
      var t = $('e-token').value.trim(), u = $('e-url').value.trim();
      speicherSchreiben('pg-server', u);
      if (!t || !u) { melde('Bitte Schlüssel und Adresse eingeben.', 'fehler'); return; }
      var r = pg('geraetEinrichten', t, u);
      if (r && r.ok) { $('e-token').value = ''; melde('Gerät eingerichtet. Jetzt „Schicht beginnen".', 'ok'); statusAktualisieren(); ansichtEinrichtung(); }
      else melde((r && r.fehler) || 'Fehler', 'fehler');
    };
  }

  // ------------------------------------------------------------------ Router
  var letzterHash = null;
  function ansicht() {
    var h = location.hash || '#erfassen';
    window.PG_erfassung = null;
    var tab = h.split('/')[0].split('?')[0].substr(1);
    Array.prototype.forEach.call(document.querySelectorAll('.tabs a'), function (a) {
      a.className = (a.dataset.tab === tab || (tab === 'fall' && a.dataset.tab === 'faelle')) ? 'aktiv' : '';
    });
    var m;
    if (!app()) { inhalt.innerHTML = '<div class="warnung w-rot">Diese Seite läuft nur in der Parkguard-App.</div>'; return; }
    if (!pg('eingerichtet') && tab !== 'einrichtung') { location.replace('#einrichtung'); return; }
    if ((m = /^#erfassen\/(.+)$/.exec(h))) ansichtErfassen(decodeURIComponent(m[1]));
    else if (tab === 'erfassen') ansichtErfassen(null);
    else if ((m = /^#fall\/(.+)$/.exec(h))) ansichtFall(decodeURIComponent(m[1]));
    else if (tab === 'faelle') ansichtFaelle();
    else if (tab === 'verlauf') ansichtVerlauf();
    else if (tab === 'einrichtung') ansichtEinrichtung();
    else ansichtErfassen(null);
    window.scrollTo(0, 0);
    letzterHash = h;
  }
  window.addEventListener('hashchange', function () {
    if (window.PG_verlassen && letzterHash && /^#erfassen/.test(letzterHash) && location.hash !== letzterHash) {
      var weiter = window.PG_verlassen();
      if (!weiter) { history.replaceState(null, '', letzterHash); return; }
    }
    window.PG_verlassen = null;
    ansicht();
  });

  function themeWechsel() {
    var hell = document.documentElement.getAttribute('data-theme') === 'light';
    if (hell) { document.documentElement.removeAttribute('data-theme'); speicherSchreiben('portal-theme', 'dark'); }
    else { document.documentElement.setAttribute('data-theme', 'light'); speicherSchreiben('portal-theme', 'light'); }
  }

  // ------------------------------------------------------------------ App-Update aus dem Portal
  var upd = { stand: null, laedt: false, prozent: 0 };
  function updateMoeglich() { return !!(window.Parkflow && window.Parkflow.updatePruefen); }
  function updatePruefen() { if (updateMoeglich() && !upd.laedt) { try { window.Parkflow.updatePruefen(); } catch (e) { } } }
  function updateInstallieren() {
    if (!updateMoeglich() || upd.laedt) return;
    upd.laedt = true; upd.prozent = 0; updateAnzeigen();
    try { window.Parkflow.updateInstallieren(); } catch (e) { upd.laedt = false; melde('Update nicht möglich', 'fehler'); updateAnzeigen(); }
  }
  function updateText() {
    var s = upd.stand;
    if (upd.laedt) return 'Lade Update … ' + upd.prozent + ' %';
    if (!s) return '';
    if (!s.ok) return 'Update-Prüfung: ' + (s.fehler || 'nicht möglich');
    return s.neu ? 'Neue Version verfügbar: Build ' + s.verfuegbar + ' (installiert: Build ' + s.eigener + ')' : 'App ist aktuell (Build ' + s.eigener + ').';
  }
  function updateAnzeigen() {
    var b = $('update-hinweis'), s = upd.stand;
    if (b) {
      var zeigen = upd.laedt || (s && s.ok && s.neu);
      b.hidden = !zeigen;
      if (zeigen) {
        b.innerHTML = '<span>' + esc(updateText()) + '</span>' + (upd.laedt ? '' : '<button type="button" onclick="PG.updateInstallieren()">Aktualisieren</button>');
      }
    }
    var e = $('e-update-info');
    if (e) {
      e.textContent = updateText() || 'Noch nicht geprüft.';
      var k = $('e-update');
      if (k) {
        k.disabled = upd.laedt || !updateMoeglich();
        k.textContent = (s && s.ok && s.neu) ? 'Jetzt aktualisieren' : 'Nach Update suchen';
      }
    }
  }
  window.parkguardUpdate = function (json) {
    var r; try { r = typeof json === 'string' ? JSON.parse(json) : json; } catch (e) { return; }
    if (r.art === 'pruefen') { upd.stand = r; }
    else if (r.art === 'laden' && r.ok) { upd.laedt = true; upd.prozent = r.prozent || 0; }
    else if (r.art === 'bereit') { upd.laedt = false; melde('Installation geöffnet – bitte mit „Installieren“ bestätigen.', 'ok'); }
    else { upd.laedt = false; melde(r.fehler || 'Update fehlgeschlagen', 'fehler'); }
    updateAnzeigen();
  };

  window.PG = { schicht: schicht, jetztUebertragen: jetztUebertragen, themeWechsel: themeWechsel, paketAktualisieren: paketAktualisieren,
    updateInstallieren: updateInstallieren, updatePruefen: updatePruefen };

  // ------------------------------------------------------------------ Start
  paketLaden();
  statusAktualisieren();
  gpsStarten();
  ansicht();
  setInterval(statusAktualisieren, 10000);
  setTimeout(updatePruefen, 3000);                       // beim Start einmal nachsehen
  setInterval(updatePruefen, 4 * 60 * 60 * 1000);        // und danach alle 4 Stunden
  document.addEventListener('visibilitychange', function () { if (!document.hidden) statusAktualisieren(); });
})();
