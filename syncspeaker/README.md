# SyncSpeaker – Prototyp

Mehrere Android-Geräte spielen denselben Titel zeitgleich ab, auf Bruchteile einer Millisekunde genau,
und sind zusammen lauter als jedes einzelne Gerät.

Ein Gerät ist **Host**: Es wählt die Musik, verteilt sie und spielt selbst mit. Alle anderen treten als
**Lautsprecher** bei. Alle Geräte müssen im selben WLAN sein.

## Bedienung

1. APK auf allen Geräten installieren (Installation aus unbekannten Quellen erlauben).
2. Auf einem Gerät **„Als Host starten“**, auf den anderen **„Als Lautsprecher beitreten“**.
   Die Lautsprecher finden den Host automatisch. Klappt das nicht (z. B. Gäste-WLAN), die beim Host
   angezeigte IP-Adresse eingeben.
3. **Klick-Test** laden und **▶** drücken. Bei perfektem Gleichlauf hört man einen einzigen Klick.
   Ein „Flam“ (Doppelklick) bedeutet Versatz.
4. Bei Versatz den Lautsprecher **kalibrieren**: Gerät direkt neben den Host legen, beide gut hörbar laut
   stellen, „Kalibrieren“ tippen. Das Host-Mikrofon misst drei Doppel-Pieptöne und korrigiert die
   Latenz des Lautsprechers. Feinkorrektur geht auch nach Gehör mit „früher/später“.
5. **Audiodatei wählen** (MP3, M4A/AAC, FLAC, OGG, WAV …) und **▶**.

Tipps: App im Vordergrund lassen (der Bildschirm bleibt an), Energiesparmodus aus, Lautstärke an jedem
Gerät einstellen, keine Bluetooth-Lautsprecher (deren Verzögerung schwankt). Die Kalibrierung gilt
relativ zum aktuellen Host: Nach einem Host-Wechsel neu kalibrieren.

## Warum der Ansatz funktioniert

Uhrzeiten abzugleichen reicht nicht: Wie lange ein Gerät von `play()` bis zum hörbaren Ton braucht,
schwankt bei jedem Start (Aufwachen des Audiosystems, Puffergrößen, Mixer-Takt). Deshalb gibt es hier
keinen „Start um Uhrzeit X“. Stattdessen:

- **Durchgehender Audiostrom.** Jedes Gerät hält einen AudioTrack dauerhaft offen und schreibt ohne
  Pause, notfalls Stille. Das Audiosystem geht nie in den Standby, die Latenz bleibt konstant.
- **Messen statt hoffen.** `AudioTrack.getTimestamp()` meldet, welches Sample zu welcher Zeit am
  Ausgang war. Daraus berechnet das Gerät vor jedem 10-ms-Block, wann dieser Block zu hören sein wird
  und welche Stelle des Titels dann laufen muss.
- **Gemeinsame Uhr.** NTP-artiger Abgleich mit dem Host über UDP, 10× pro Sekunde. Verwendet werden
  die Messungen mit der kürzesten Laufzeit, gewichtet und mit Drift-Schätzung.
- **Nachregeln wie ein Plattenspieler.** Kleine Abweichungen gleicht ein PI-Regler über das
  Abspieltempo aus (höchstens ±0,25 %, unhörbar). Bekannte Taktabweichungen werden vorgesteuert.
  Erst bei mehr als 10 ms springt das Gerät an die richtige Stelle.
- **Akustische Kalibrierung.** Manche Verzögerungen nach dem Zeitstempel (Verstärker, DSP) meldet
  Android nicht. Die Kalibrierung misst sie mit Chirp-Signalen und Kreuzkorrelation. Beide Signale
  liegen in derselben Aufnahme, deshalb spielt die Latenz des Mikrofons keine Rolle.
- **Identische Samples.** Der Host dekodiert und rechnet auf 48 kHz um und verteilt rohe PCM-Daten.
  So haben alle Geräte bitgenau dasselbe Signal, ohne Decoder-Unterschiede.

## Physik: Was „lauter“ realistisch heißt

- Gleichlaufende Quellen addieren sich im Mittel mit **+3 dB pro Verdopplung** (10·log10 N):
  100 Geräte ≈ +20 dB, 1000 ≈ +30 dB gegenüber einem Gerät. +6 dB pro Verdopplung gibt es nur an
  Stellen, an denen die Wellen phasengleich ankommen.
- Schall braucht etwa **2,9 ms pro Meter**. Bei verteilten Geräten bestimmt die Aufstellung die
  Laufzeitunterschiede. Gleichlauf besser als etwa 1 ms bringt deshalb hörbar nichts mehr.
- Wichtig ist vor allem, keine Echos zu erzeugen (ab etwa 20–30 ms Versatz hörbar). Genau das löst der
  geregelte Gleichlauf.

## YouTube und Spotify

Direkt einbinden lassen sich beide nicht:

- **Kein Zugriff auf die Audiodaten.** Spotify und YouTube liefern Audio verschlüsselt (DRM) und nur
  in ihre eigenen Player. Für den Gleichlauf braucht die App aber die rohen Samples.
- **Offizielle SDKs** (Spotify App Remote, YouTube-Player) können nur „Play/Pause/Springe zu“
  fernsteuern. Jede App puffert und startet unterschiedlich schnell: typischerweise Dutzende bis
  Hunderte Millisekunden Versatz, also genau die Echos aus dem ersten Versuch.
- **Mitschneiden** des Tons anderer Apps (Android `AudioPlaybackCapture`) geht nur, wenn die Quell-App
  es erlaubt. Bei geschützten Streaming-Inhalten ist das in der Regel nicht der Fall, und es
  widerspräche den Nutzungsbedingungen.

Was geht:

- **Eigene Audiodateien**: gekaufte Downloads (z. B. MP3 von Bandcamp oder Amazon), eigene
  Aufnahmen, lizenzfreie Musik. Das kann der Prototyp jetzt schon.
- **Mögliche Erweiterung „Live-Eingang“**: Der Host nimmt ein Audiosignal auf (USB-Audio-Interface
  oder Mikrofon) und verteilt es mit fester Verzögerung (z. B. 0,5 s) an alle. Damit ginge jede
  Quelle, die man ohnehin hörbar abspielt, also auch ein anderes Handy mit Spotify. Gleichlauf und
  Technik sind dieselben wie oben.

## Aufbau

```
app/src/main/java/io/riemer/syncspeaker/
  core/   reine Kotlin-Logik, per JVM-Tests geprüft
          SyncEngine, SyncController (Regler), PlaybackClock (Zeitstempel → Ausgabezeit),
          ClockEstimator (Uhrenabgleich), CalibrationAnalyzer + Fft, Resampler, Signals
  net/    Protokoll (TCP), Zeitserver/-client (UDP), Diensterkennung (mDNS/NSD)
  audio/  AudioTrack-Ausgabe, Decoder (MediaCodec), Mikrofonaufnahme
  Host.kt, Client.kt, App.kt, MainActivity.kt
```

## Bauen und testen

- **Android Studio**: Ordner `syncspeaker` öffnen, „Run“. Oder auf der Kommandozeile
  `./gradlew assembleDebug` (APK unter `app/build/outputs/apk/debug/`) und `./gradlew test`.
- **Ohne Android-SDK**: `tools/build-apk-ohne-sdk.sh`. Die Voraussetzungen stehen im Skript.

Die Tests simulieren unter anderem ein Audiosystem in virtueller Zeit (Mixer-Takt, Puffer,
Ausgabelatenz, falsch gehende Quarze, verrauschte Zeitstempel, Aussetzer) und ein WLAN mit
Jitter und Ausreißern. Sie prüfen, dass jedes Sample zur richtigen Zeit am Lautsprecher ankommt.
Dazu kommen echte Netzwerk-Tests über Loopback (Uhrenabgleich, bitgenaue Titelübertragung).

## Grenzen des Prototyps

- Auf echten Geräten noch nicht erprobt: Die Algorithmen sind simuliert, die App ist auf
  Kompilierbarkeit und Netzwerkfunktion getestet.
- Titel bis 8 Minuten, als PCM im Speicher (etwa 46 MB für 4 Minuten). Die Übertragung an jeden
  Lautsprecher dauert ein paar Sekunden. Gespielt wird schon während der Übertragung.
- Die App muss im Vordergrund bleiben (kein Hintergrunddienst).
- Geräte ohne Audio-Zeitstempel laufen in einem ungenaueren Ersatzmodus. Die App zeigt das an.
