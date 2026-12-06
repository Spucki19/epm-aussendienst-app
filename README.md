# EPM Außendienst – App

Eigene Android-App für den EPM-Außendienst. Aufbau in Stufen:

- **Stufe 1 (dieser Stand): Druckertest.** Ein Knopf verbindet sich mit dem gekoppelten
  Bixolon SPP-R200III und druckt einen Testbeleg direkt per Bluetooth (ESC/POS), ohne Auswahl.
- Stufe 2: Vollbild auf das EPM-Portal, Zettel druckt automatisch mit Logo.
- Stufe 3: GPS-Geofence für Schichtbeginn/-ende.
- **Offline-Betrieb (in Arbeit):** lokaler Speicher, Warteschlange, Aktenzeichen mit Prüfziffer,
  Hintergrund-Übertragung und stündliche Erinnerung. Schnittstelle: `docs/offline-schnittstelle.md`.

## APK bekommen (ohne Android Studio)

Die APK wird bei jedem Stand automatisch gebaut (GitHub Actions → „APK bauen").
Unter **Actions → letzter Lauf → Artifacts → EPM-Druckertest-APK** herunterladen,
auf dem Android-Gerät entpacken und installieren („Installation aus unbekannten Quellen" erlauben).

## Drucker vorbereiten (einmalig je Gerät)

1. Bixolon SPP-R200III einschalten.
2. Android → Einstellungen → Bluetooth → Gerät koppeln.
3. App öffnen → „Testdruck".

## Technik

- Kotlin, minSdk 24, ESC/POS über RFCOMM (UUID 00001101-…).
- Kein Hersteller-SDK nötig.
