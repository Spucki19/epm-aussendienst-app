# Parkguard – Offline-Betrieb: Schnittstelle zum Portal

Stand: 06.12.2026 · Gegenstück zu `app/src/main/java/de/epm/aussendienst/offline/`

Parkguard arbeitet während der Schicht komplett gegen den lokalen Speicher. Das Portal
liefert vorher das Schichtpaket und nimmt danach Fälle und Fotos entgegen. Alle Aufrufe
tragen den Geräte-Schlüssel als `Authorization: Bearer <geraete_token>`. Der Schlüssel
wird bei der Einrichtung im Büro auf das Gerät gelegt und steht **nie** im Quellcode
(dieses Repository ist öffentlich).

## 1. Schichtpaket abholen

`GET /api/v1/parkguard/schichtpaket`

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
  "aktenzeichen": { "jahr": 26, "letzte_nummer": 10456 },
  "stand": "2026-12-06T07:00:00+01:00"
}
```

- `modus`: `fest` = nur zugewiesene Objekte, `springer` = alle manuell bestreiften Objekte.
- `historie`: nur Kennzeichen, Objekt, Datum der letzten 30 Tage (keine Halterdaten).
- `aktenzeichen.letzte_nummer`: höchste laufende Nummer, die der Server für diesen MA im
  laufenden Jahr kennt (oder `null`). Kennt das Gerät den MA noch nicht, zählt es
  **500 Nummern darüber** weiter (Gerätewechsel).

## 2. Fall hochladen

`POST /api/v1/parkguard/fall` · `Content-Type: application/json`

```json
{
  "id": "c0b1…-uuid",
  "aktenzeichen": "1261587101233",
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

Antwort: `{"ok": true}`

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

Aufbau (13 Ziffern): `Q JJ MMMM LLLLL P`

- `Q` Quelle (1 = Außendienst), `JJ` Jahr, `MMMM` MA-Nummer,
  `LLLLL` laufende Nummer (5-stellig, jedes Jahr ab **10123**), `P` Prüfziffer (Pflicht).
- Prüfziffer nach dem **Damm-Verfahren**: erkennt jeden Einzelziffer-Fehler und jeden
  Zahlendreher benachbarter Ziffern, ergibt immer genau eine Ziffer 0–9.
- Beispiel: `1 26 1587 10123` → Prüfziffer `3` → `1261587101233`.

Referenz für Parkhub (Python), identisch zur App:

```python
DAMM = [
    [0, 3, 1, 7, 5, 9, 8, 6, 4, 2], [7, 0, 9, 2, 1, 5, 4, 8, 6, 3],
    [4, 2, 0, 6, 8, 7, 1, 3, 5, 9], [1, 7, 5, 0, 9, 8, 3, 4, 2, 6],
    [6, 1, 2, 3, 0, 4, 5, 9, 7, 8], [3, 6, 7, 4, 2, 0, 9, 5, 8, 1],
    [5, 8, 6, 9, 7, 2, 0, 1, 3, 4], [8, 9, 4, 5, 3, 6, 2, 0, 1, 7],
    [9, 4, 3, 8, 6, 1, 7, 2, 0, 5], [2, 5, 8, 1, 4, 3, 6, 7, 9, 0],
]

def pruefziffer(ziffern: str) -> int:
    z = 0
    for c in ziffern:
        z = DAMM[z][int(c)]
    return z

def aktenzeichen_gueltig(az: str) -> bool:
    s = "".join(c for c in az if c.isdigit())
    return len(s) == 13 and pruefziffer(s) == 0
```

Einsatz in Parkhub: Zahlungseingänge (Verwendungszweck), Bürger-Portal, Einsprüche,
Eingaben im Büro. Bei ungültiger Prüfziffer kann Parkhub Kandidaten mit einer
vertauschten oder einer falschen Ziffer vorschlagen, die gültig sind und existieren.

## 5. Erfassungsseiten (window.Parkguard)

Die Erfassungsseiten rufen die App über `window.Parkguard.*` auf (siehe
`ParkguardBruecke.kt`). Wichtige Abläufe:

1. `schichtBeginnen()` im WLAN → Ergebnis an `window.parkguardSchichtpaket(json)`.
2. `fallAnlegen(json)` → `fotoSpeichern(...)` → `fallDrucken(id)` liefert das Aktenzeichen
   → Druck über `window.Parkflow.drucke(...)` → Ticketfoto → `fallAbschliessen(id)`.
3. „Fahrer weggefahren": `daten.weggefahren = true` + Foto `leere_stelle`, dann direkt
   `fallAbschliessen(id)` (Aktenzeichen wird dabei vergeben).
4. Korrektur vor Ort: `fallKorrigieren(id, "kennzeichen" | "adresse", begruendung)`
   liefert den neuen Fall.
5. `schichtBeenden()` geht immer. Übertragung läuft unabhängig im Hintergrund,
   Erinnerung jede Stunde, solange etwas offen ist.
6. Ohne Abgleich seit über 24 Stunden lehnt `fallAnlegen` neue Fälle ab.

**Offen für Schritt 1:** Der Ticketdruck lädt die Druckvorlage heute vom Portal
(`vorlage_url`). Für den Offline-Druck muss die Vorlage mit in die App bzw. lokal
gerendert werden.
