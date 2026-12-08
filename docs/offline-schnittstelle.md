# Parkguard – Offline-Betrieb: Schnittstelle zum Portal

Stand: 06.12.2026 · Gegenstück zu `app/src/main/java/de/epm/aussendienst/offline/`

Parkguard arbeitet während der Schicht komplett gegen den lokalen Speicher. **Parkhub**
(EPM-Verwaltung, nicht das Portal) liefert vorher das Schichtpaket und nimmt danach Fälle
und Fotos entgegen. Die Parkhub-Adresse wird bei der Einrichtung gesetzt
(`Parkguard.geraetEinrichten(token, parkhubUrl)`, Testserver: Port 8090). Nur das
Drucklogo kommt weiterhin vom Portal. Alle Aufrufe
tragen den Geräte-Schlüssel als `Authorization: Bearer <geraete_token>`. Der Schlüssel
wird bei der Einrichtung im Büro auf das Gerät gelegt und steht **nie** im Quellcode
(dieses Repository ist öffentlich).

## 1. Schichtpaket abholen

`GET /api/v1/parkguard/schichtpaket[?modus=fest|springer]`

Antwort (Beispiel):

```json
{
  "ma_nr": "1587",
  "modus": "fest",
  "objekte": [ { "kba": "2125", "name": "…", "adresse": "…", "bundesland": "MV",
                 "gps": { "lat": 54.09, "lon": 12.13, "radius_m": 150 }, "regeln": { } } ],
  "katalog": [ { "code": "…", "text": "…", "betrag": 30.0 } ],
  "whitelist": [ { "kba": "2125", "kennzeichen": "HRO-AB123", "von": null, "bis": null } ],
  "historie": [ { "kennzeichen": "HRO-AB123", "kba": "2125", "datum": "2026-12-05" } ],
  "aktenzeichen": { "quelle": "2", "jahr": 26, "letzte_nummer": 10456 },
  "zahlung": { "kontoinhaber": "…", "iban": "DE…", "iban_anzeige": "DE.. .... ....", "bic": "…",
               "bank": "…", "absender": "…", "registerinfo": "…", "kontakt": "…" },
  "stand": "2026-12-06T07:00:00+01:00"
}
```

- `objekte[].ort` und `objekte[].strasse` (empfohlen): Die App wählt Objekte über Stadt → Straße.
  Fehlen die Felder, zerlegt sie `adresse` ("Straße Nr, PLZ Ort" oder "Straße Nr, Ort").
- `objekte[].gps` darf `null` sein (Koordinaten werden in Parkhub nachgepflegt) – die App
  prüft den GPS-Radius nur, wenn er gesetzt ist. `bundesland` Standard `MV`.
- `modus`: `fest` = nur zugewiesene Objekte, `springer` = alle manuell bestreiften Objekte.
- `katalog[].betrag` und `zahlung` braucht die App für das **Offline-Ticket**
  (Betrag, Bankblock, GiroCode). Das Drucklogo holt die App bei Schichtbeginn von
  `/mobil/drucklogo.png` und speichert es auf dem Gerät.
- `historie`: nur Kennzeichen, Objekt, Datum der letzten 30 Tage (keine Halterdaten).
- `aktenzeichen.letzte_nummer`: höchste laufende Nummer, die der Server für diesen MA im
  laufenden Jahr kennt (oder `null`). Kennt das Gerät den MA noch nicht, zählt es
  **500 Nummern darüber** weiter (Gerätewechsel).

## 2. Fall hochladen

`POST /api/v1/parkguard/fall` · `Content-Type: application/json`

```json
{
  "id": "c0b1…-uuid",
  "aktenzeichen": "226158710123",
  "kassenzeichen": "2261587101233",
  "status": "abgeschlossen",
  "ma_nr": "1587",
  "erstellt": 1765000000000,
  "korrektur_von": null,
  "ersetzt_durch": null,
  "offline_erfasst": true,
  "letzte_nummer": 10123,
  "daten": { "kba": "2125", "kennzeichen": "HRO-AB123", "tatbestand": "…",
             "weggefahren": false },
  "fotos": [ { "id": "…", "art": "ticket", "sha256": "…", "aufgenommen": 1765000000000,
               "lat": 54.09, "lon": 12.13 } ]
}
```

Antwort: `{"ok": true}` oder `{"ok": false, "fehler": "…"}`

- Parkhub prüft Aktenzeichen/Kassenzeichen vor der Übernahme (Quelle 2, Jahr, Stellen 4–7 =
  MA-Kürzel des Geräts, Modulo-11). Bei `ok:false` bleibt der Fall auf dem Gerät, der Fehler
  wird am Fall vermerkt und die App versucht es erneut.
- **`id` ist der Schlüssel.** Kommt derselbe Fall zweimal (Verbindungsabbruch), legt das
  Portal ihn nur einmal an und antwortet trotzdem `{"ok": true}`.
- `status = "storniert_vor_ort"`: Korrektur vor Ort. `daten.storno_vor_ort` enthält
  `grund` (`kennzeichen` | `adresse`), `begruendung`, `zeit`, `neuer_fall`.
- `daten.weggefahren = true`: „Fahrer weggefahren", Fall geht in die Postbearbeitung.
- `letzte_nummer` aktualisiert den Aktenzeichen-Stand des MA auf dem Server.
- Jeder Fall bekommt in Parkhub die Markierung „offline erfasst" und durchläuft den
  nachträglichen Abgleich (Whitelist zur Tatzeit inkl. rückwirkender Freischaltung,
  Buchungen, Pausen/Störungen, Dubletten).

## 3. Foto hochladen

`POST /api/v1/parkguard/foto` · `Content-Type: image/jpeg` · Rumpf = JPEG

| Kopfzeile | Inhalt |
| --- | --- |
| `X-Foto-Id` | ID des Fotos (Schlüssel, doppelter Eingang ersetzt) |
| `X-Fall-Id` | ID des Falls |
| `X-Foto-Art` | `kennzeichen`, `gesamt`, `schild`, `ticket`, `leere_stelle` |
| `X-Foto-Stufe` | `klein` (über Mobilfunk) oder `original` (im WLAN) |
| `X-Foto-Sha256` | Prüfsumme des **Originals** (auch beim kleinen Foto) |

Antwort: `{"ok": true}`

- Über Mobilfunk kommt zuerst `klein`, später im WLAN `original`. Das Original ersetzt
  das kleine Foto. Bei `original` prüft das Portal die Prüfsumme gegen `X-Foto-Sha256`
  und antwortet bei Abweichung `{"ok": false}`.
- Erst wenn Fall **und** alle Originale bestätigt sind, löscht das Gerät die Daten.

## 4. Aktenzeichen und Prüfziffer

Das Handy vergibt die Nummer selbst, Parkhub **übernimmt** sie und zieht keine eigene.

Aktenzeichen (12 Stellen): `Q JJ EEEE NNNNN`

- `Q` Quelle (1 = Kamera, 2 = Mobil/Außendienst), `JJ` Jahr, `EEEE` Einheit
  (Außendienst = 4-stelliges MA-Kürzel), `NNNNN` laufende Nummer je Einheit und Jahr,
  Start **10123**.
- Kassenzeichen (13 Stellen) = Aktenzeichen + Prüfziffer (Pflicht).
- Prüfziffer **Modulo 11** wie im bisherigen Fachverfahren und in Parkhub
  (`aktenzeichen.py`): Gewichte von rechts zyklisch 2,3,4,5,6,7;
  `rest = (11 − summe mod 11) mod 11`; bei `rest == 10` → 0.
- Beispiel: Mobil, MA 1590, 2026 → Aktenzeichen `226159010123`,
  Kassenzeichen `2261590101236`.
- Die Quelle kann das Portal im Schichtpaket mitgeben:
  `"aktenzeichen": {"quelle": "2", "jahr": 26, "letzte_nummer": 10456}`.

## 5. Erfassungsseiten (window.Parkguard)

Die Erfassungsseiten rufen die App über `window.Parkguard.*` auf (siehe
`ParkguardBruecke.kt`). Wichtige Abläufe:

1. `schichtBeginnen()` im WLAN → Ergebnis an `window.parkguardSchichtpaket(json)`.
2. `fallAnlegen(json)` → `fotoSpeichern(...)` → `fallDrucken(id)` liefert das Aktenzeichen
   und das Kassenzeichen → Druck über `window.Parkflow.drucke(...)` → Ticketfoto → `fallAbschliessen(id)`.
3. „Fahrer weggefahren": `daten.weggefahren = true` + Foto `leere_stelle`, dann direkt
   `fallAbschliessen(id)` (Aktenzeichen wird dabei vergeben).
4. Korrektur vor Ort: `fallKorrigieren(id, "kennzeichen" | "adresse", begruendung)`
   liefert den neuen Fall.
5. `schichtBeenden()` geht immer. Übertragung läuft unabhängig im Hintergrund,
   Erinnerung jede Stunde, solange etwas offen ist.
6. Ohne Abgleich seit über 24 Stunden lehnt `fallAnlegen` neue Fälle ab.

**Offline-Druck:** `window.Parkguard.ticketDrucken(id)` vergibt die Nummern, füllt die
lokale Thermo-Vorlage (`app/src/main/assets/ticket/thermo.html`, gleiches Layout wie die
Portal-Vorlage) und druckt sie per Bluetooth. Als Zahlnummer steht das **Kassenzeichen**
(13 Stellen, mit Prüfziffer) auf dem Ticket und im GiroCode-Verwendungszweck.
Zeuge = Einheit/MA-Kürzel (Stellen 4–7 des Aktenzeichens).

## 6. Lokale Erfassungsseiten (Stand 07.12.2026)

Die Erfassung liegt jetzt **in der App** unter `app/src/main/assets/parkguard/`
(`index.html`, `parkguard.css`, `parkguard.js`) und wird über
`https://appassets.androidplatform.net/seiten/index.html` geladen (sicherer Ursprung, damit Kamera
und GPS im WebView funktionieren). `SeitenHandler.kt` liefert zuerst `filesDir/seiten/<pfad>`
(später nachgeladene Programm-Updates der Seiten), sonst die mitgelieferten Assets.
Das Portal wird für die Erfassung nicht mehr geladen.

Ansichten (Hash): `#erfassen`, `#erfassen/<id>` (Fall in Arbeit bearbeiten / Neuerfassung nach
Korrektur), `#fall/<id>`, `#faelle` (nur offene, noch auf dem Gerät), `#verlauf` (alles, 60 Tage),
`#einrichtung` (Geräte-Schlüssel, Parkhub-Adresse, Testdruck).

Ablauf in der Oberfläche:

1. Schichtbeginn lädt das Paket (Netz nötig). Ohne Netz läuft die Erfassung mit dem gespeicherten
   Paket weiter, solange der letzte Abgleich unter 24 Stunden alt ist.
2. Objekt aus dem Paket (bei GPS automatisch das Objekt, in dessen Bereich man steht; Hinweis,
   wenn man außerhalb des Bereichs ist; ohne `gps` keine Prüfung). Tatort = Objektadresse, änderbar.
3. Prüfungen offline: Whitelist (Objekt + Zeitraum), heute schon erfasst, Wiederholungstäter
   (Historie 30 Tage + Fälle auf dem Gerät).
4. Pflichtfotos `kennzeichen` und `gesamt`, optional `schild`. Danach „Fall speichern & Ticket
   drucken" → `fallAnlegen` + `fotoSpeichern` + `ticketDrucken`.
5. Fallansicht: Ticketfoto (`ticket`) ist Pflicht, erst dann `fallAbschliessen`.
6. „Fahrer weggefahren" (erst nach Kennzeichen- und Gesamtfoto): Grund wählen →
   `fallWeggefahren(id, grund)` → Foto `leere_stelle` → `fallAbschliessen`.
   Das 5-Minuten-Fenster sperrt nicht, sondern wird am Fall vermerkt
   (`daten.weggefahren_im_zeitfenster`, `daten.weggefahren_minuten`).
7. Korrektur vor Ort: Grund + Begründung → `fallKorrigieren` → Neuerfassung öffnet sich vorbelegt.

Neue Brücken-Methoden (zusätzlich zu Abschnitt 5):

| Methode | Zweck |
| --- | --- |
| `verlauf()` | alle Fälle auf dem Gerät + Kurzinfo bereits übertragener (60 Tage) |
| `fallVerwerfen(id)` | noch nicht gedruckten Fall löschen (nicht bei Neuerfassung aus Korrektur) |
| `fallWeggefahren(id, grund)` | `waehrend_erfassung` \| `waehrend_druck` \| `ticket_nicht_angenommen` |
| `fotoVorschau(fallId, fotoId)` | kleine Fassung als data-URL für die Anzeige |
| `paketAktualisieren()` | Schichtpaket neu holen, ohne die Schicht neu zu starten |
| `status()` | zusätzlich `schicht_start`, `ma_nr`, `eingerichtet`, `paket_da` |

Zusätzliche Felder in `daten` (gehen mit dem Fall an Parkhub): `objekt_name`, `tatbestand_text`,
`betrag`, `kennzeichen_art`, `land`, `fahrzeug`, `tatzeit` (lokal, `JJJJ-MM-TTTHH:MM`), `tatort`,
`notiz`, `lat`/`lon`, `gps_genauigkeit_m`, `gps_abstand_m`, `gps_im_bereich`, `geraet`,
`weggefahren_grund`, `weggefahren_zeit`.

## 7. Buchungen (EasyPark, ParkArea, weitere Anbieter)

Parkguard prüft vor dem Ticket, ob das Kennzeichen zur Tatzeit eine gültige Buchung hat –
anbieterneutral. Die App spricht nie selbst mit einem Anbieter, sondern nur mit Parkhub.

**Offline – im Schichtpaket** (optional, neues Feld):

```json
"buchungen": [ { "anbieter": "parkarea", "kba": "2125", "kennzeichen": "HRO-AB123",
                 "von": "2026-12-07T20:00", "bis": "2026-12-08T06:00" } ]
```

Gedacht für alles, was **vorher gebucht** ist (z. B. nächtliche Vermietung über ParkArea).
Nur Buchungen für die Objekte des Mitarbeiters und den Schichtzeitraum, nur Kennzeichen + Zeitraum.

**Live – mit Netz** (für spontane Buchungen, z. B. EasyPark):

`GET /api/v1/parkguard/buchung?kennzeichen=…&kba=…&zeit=JJJJ-MM-TTTHH:MM` · Bearer-Geräteschlüssel

Antwort: `{"gueltig": true, "anbieter": "easypark", "bis": "2026-12-07T18:00"}` bzw.
`{"gueltig": false}`. Parkhub fragt dafür alle angebundenen Anbieter ab. Die App wartet höchstens
ein paar Sekunden; ohne Antwort wird ohne Hinweis weitergearbeitet.

Bei einem Treffer zeigt die App „Gültige …-Buchung zur Tatzeit – in der Regel KEIN Ticket" und fragt
vor dem Druck nach. Der nachträgliche Abgleich in Parkhub (Abschnitt 2) bleibt die letzte Sicherung.

## 8. Prüfpunkt Mandantentrennung (Pflicht für Parkhub)

Das Schichtpaket darf **nur** Daten der Objekte enthalten, die dem Mitarbeiter zugewiesen sind
(Springer: alle manuell bestreiften Objekte). Das gilt besonders für `whitelist`, `historie` und
`buchungen`: keine Einträge fremder Objekte oder Kunden. Die App filtert nicht nach – sie zeigt und
prüft, was Parkhub liefert.

## 9. Gerät koppeln per Einmal-Code (QR-Code / 6 Ziffern) – Auftrag an Parkhub

Ziel: Kein Abtippen des langen Geräte-Tokens mehr. Das Büro legt in Parkhub unter **Geräte** ein
Gerät an, Parkhub zeigt einen **QR-Code** und darunter einen **6-stelligen Code**. Das Handy scannt
den QR-Code mit der normalen Kamera (oder man tippt die 6 Ziffern in Parkguard → Einstellungen ein),
Parkguard tauscht den Code gegen den Token und ist eingerichtet. Der Token wird nie angezeigt.

**Regeln für den Code (Pflicht):**
- 6 Ziffern, kryptografisch zufällig, eindeutig unter den gerade gültigen Codes.
- **Einmalig:** nach erfolgreichem Einlösen sofort ungültig.
- **15 Minuten gültig** (Wert in Parkhub einstellbar), danach ungültig.
- **Schutz gegen Durchprobieren:** nach 5 Fehlversuchen von derselben Adresse 15 Minuten Sperre
  (Antwort 429); zusätzlich wird ein Code nach 10 Fehlversuchen insgesamt ungültig.
- Kein Netz-Zwang (Koppeln soll auch unterwegs gehen).
- Jedes Einlösen protokollieren (Zeit, Adresse, Handymodell). In der Geräteliste: „gekoppelt am … mit …“.
- Neuer Code für ein bestehendes Gerät = neuer Token; der alte Token wird damit ungültig.

**QR-Code-Inhalt:** eine Parkhub-Seite, z. B. `{parkhub}/koppeln/482915`. Die Seite zeigt den Code
groß an und leitet an die App weiter (automatisch und per Knopf „In Parkguard öffnen“):

```
intent://einrichten?code=482915&server=<parkhub-adresse url-kodiert>#Intent;scheme=parkguard;package=de.epm.aussendienst;end
```

(Die App reagiert auf `parkguard://einrichten?code=…&server=…`. Der Umweg über `intent://` ist nötig,
weil Kamera-Apps eigene Link-Arten nicht immer direkt öffnen.)

**Endpunkt:** `POST /api/v1/parkguard/koppeln` – **ohne** Bearer-Token.

Anfrage: `{"code":"482915","modell":"samsung SM-A525F","android":"14"}`

Antworten:
- `200 {"token":"<geraete_token>","ma_nr":"1529","bezeichnung":"Testhandy"}`
- `404 {"fehler":"Code unbekannt"}`
- `410 {"fehler":"Code abgelaufen oder schon benutzt"}`
- `429 {"fehler":"Zu viele Versuche – bitte 15 Minuten warten"}`

Außerdem: Die Seite **Geräte** muss im Parkhub-Menü für die Leitung sichtbar sein (bisher nur
über die direkte Adresse `/geraete` erreichbar).

## 10. Einrichtung und Schichtbeginn sind getrennt

Koppeln bzw. Ersteinrichtung startet **keine** Schicht und erzeugt **keinen** Schicht-/Zeitstempel.
Die App holt das Schichtpaket mit einem Parameter, der den Zweck angibt:

`GET /api/v1/parkguard/schichtpaket?zweck=<zweck>`

| zweck | wann | darf Parkhub eine Schicht/Zeit buchen? |
| --- | --- | --- |
| `einrichtung` | direkt nach dem Koppeln | **nein** |
| `aktualisieren` | „Daten laden“ während/außerhalb der Schicht | **nein** |
| `schichtbeginn` | Knopf „Schicht beginnen“ | ja |

Fehlt der Parameter (ältere App-Version), bitte wie `aktualisieren` behandeln – also nie
automatisch eine Schicht anlegen.
