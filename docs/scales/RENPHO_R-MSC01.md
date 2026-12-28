# RENPHO MorphoScan R-MSC01

Dokumentation unserer Erweiterung im Fork `EnYo15/openScale`. Upstream unterstützt diese Waage nicht.
Stand: 28.12.2026, Basis openScale 3.1.5.

| Datei (unter `android_app/app/src/`) | Inhalt |
|---|---|
| `main/.../bluetooth/scales/RMsc01Handler.kt` | Protokoll und Berechnung, Details in den Kommentaren |
| `main/.../bluetooth/ScaleFactory.kt` | Registrierung, **muss vor `MGBHandler` stehen** (gleicher Service `0xFFB0`) |
| `test/.../bluetooth/scales/RMsc01HandlerTest.kt` | Tests mit erfundenen Messwerten |
| `test/.../bluetooth/ScaleFactoryTest.kt`, `ScaleCatalog.kt` | Erkennung der Waage und feste Modell-IDs |

Die Modell-ID `renpho.r-msc01` wird mit Waage und Messungen gespeichert und darf nie geändert werden.
Erkannt werden Geräte, deren Name mit `R-MSC0` beginnt. Getestet ist nur die R-MSC01.

## Protokoll

BLE-Service `0xFFB0`, per Mitschnitt der offiziellen App ermittelt.

| Characteristic | Richtung | Zweck |
|---|---|---|
| `FFB1` | Schreiben | Handshake, Schritt 3 |
| `FFB2` | Notify | Live-Daten während der Messung, nicht entschlüsselt |
| `FFB3` | Indicate | Endergebnis in 3 Teilen |
| `FFB4` | Schreiben | nicht verwendet |
| `FFB5` | Schreiben | Handshake, Schritte 1 und 2 |

1. `FFB2` und `FFB3` abonnieren, dann den aufgezeichneten Handshake senden. Ohne dessen 3-Byte-Kopf
   (`FFB1`: 2 Byte) zeigt die Waage auf ihrem Display nur das Gewicht an.
2. Drei Teile zu je 20 Byte empfangen: Nachrichten-ID (2 Byte, little-endian), `0x26`, Teilnummer 0–2,
   16 Byte Nutzdaten. Zusammen 48 Byte.
3. Nach dem ersten Ergebnis trennen. Sonst sendet die Waage dieselbe Messung alle 17–27 s mit neuer ID.

### Aufbau des Ergebnisses (48 Byte, big-endian)

| Byte | Inhalt |
|---|---|
| 7–8 | Gewicht in Gramm = Wert + 65536 + 10 |
| 16–31 | 8 × Impedanz in 0,1 Ohm |

Reihenfolge der Impedanzen: rechter Arm, linkes Bein, rechtes Bein, Rumpf (20 kHz), dann linker Arm,
rechter Arm, linkes Bein, rechtes Bein (100 kHz).

Der 20-kHz-Wert des linken Arms fehlt. Er wird aus dessen 100-kHz-Wert und dem mittleren
Verhältnis 100 kHz / 20 kHz der drei anderen Gliedmaßen geschätzt.

## Berechnung

`Z` = Mittel beider Arme + Rumpf + Mittel beider Beine (20 kHz, in Ohm). `F` = Körperfett in %.

| Wert | Männer | Frauen (ungeprüft) |
|---|---|---|
| Körperfett % | 2,06159 × BMI + 0,04865 × Z − 61,14855 | wie Männer + 0,021 × BMI + 9,303 |
| Wasser % | 72,202 − 0,72223 × F + 0,84 | 68,651 − 0,68725 × F + 0,84 |
| Skelettmuskeln % | 57,591 − 0,57258 × F | 51,268 − 0,50404 × F |
| Protein % | 19,993 − 0,19975 × F | 22,546 − 0,27485 × F |
| Knochen kg | `RenphoBodyComposition.boneMass` + 1,30 | ebenso |
| Fettfreie Masse kg | Gewicht × (1 − F / 100) | ebenso |

Liegt `Z` außerhalb von 200–1000 Ohm, wird nur das Gewicht gespeichert.

**Grundumsatz:** openScale berechnet ihn seit 3.1.5 immer selbst. Damit er zur MorphoScan-App passt:
Einstellungen → Messarten → Grundumsatz → Formel **Katch-McArdle**. Die Formeln für Körperfett,
Körperwasser und Magermasse müssen auf „Aus“ stehen, sonst ersetzen sie die Werte der Waage.

### Genauigkeit

Typische Abweichung (RMS) von der MorphoScan-App bei 591 Messungen einer Person. Körperfett: jeder Monat
aus den übrigen Monaten vorhergesagt. Übrige Werte: mit dem Fettwert der MorphoScan-App gerechnet.

| Körperfett | Wasser | Muskeln | Protein | Knochen | Grundumsatz |
|---|---|---|---|---|---|
| 0,30 Punkte | 0,06 Punkte | 0,05 Punkte | 0,03 Punkte | 0,03 kg | 1,1 kcal |

## Bekannte Grenzen

- **Gewicht:** Unter ca. 65,5 kg und ab ca. 131 kg ist es vermutlich falsch, weil immer 65536 g addiert werden.
  Zur Klärung fehlt ein Mitschnitt in diesem Bereich.
- **Eine Person:** Alle Vergleichsdaten stammen von einem Mann. Der Einfluss der Körpergröße ist kaum geprüft.
- **Frauen:** Die Formeln sind ein Startpunkt: die Männerformel plus der Unterschied aus `RenphoBodyComposition`.
- **Handshake:** Er wird unverändert wiederholt und ist nur mit einer Waage getestet.

## Verlauf

| Datum | Änderung |
|---|---|
| 12.09.2026 | Erste Unterstützung, doppelte Messungen und Waagendisplay korrigiert |
| 13.09.2026 | Zuordnung der Impedanzen korrigiert, 100-kHz-Werte erkannt |
| 17.12.2026 | Muskeln, Knochen und Protein aus dem Körperfett abgeleitet und kalibriert |
| 28.12.2026 | openScale 3.1.5 übernommen, neue Formeln für Körperfett, Muskeln und Protein |

## Pflege

**Werte vergleichen:** Exporte beider Apps nach `vergleichsdaten/` legen. Der Ordner enthält Gesundheitsdaten
und ist absichtlich nicht in Git. Der MorphoScan-Export heißt `.csv`, ist aber eine Excel-Datei (XLS).

**Neue openScale-Version übernehmen:**

```sh
git fetch upstream --tags
git switch -c merge-vX.Y.Z
git merge vX.Y.Z
```

Konflikte sind vor allem in `ScaleFactory.kt` und `ScaleCatalog.kt` zu erwarten.

**Testen und bauen** (in `android_app/`):

```sh
export JAVA_HOME=/opt/android-studio/jbr ANDROID_HOME=$HOME/Android/Sdk
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

Die APK liegt danach in `app/build/outputs/apk/debug/`. Updates ohne Deinstallation klappen nur mit demselben
Signaturschlüssel, deshalb `~/.android/debug.keystore` sichern.
