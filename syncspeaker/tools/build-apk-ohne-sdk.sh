#!/usr/bin/env bash
# Baut eine installierbare APK ohne Android-SDK und ohne Android-Gradle-Plugin, z. B. auf einem
# Rechner ohne Zugriff auf dl.google.com. Mit Android Studio braucht man das nicht – dort genügt
# "Run" bzw. ./gradlew assembleDebug.
#
# Voraussetzungen (Debian/Ubuntu):
#   apt install openjdk-21-jdk aapt zipalign apksigner dalvik-exchange android-sdk-platform-23 zip unzip
#   KOTLINC      Pfad zu kotlinc aus kotlin-compiler-1.9.x.zip (GitHub-Release von JetBrains).
#                1.9 statt 2.x, weil dessen Standardbibliothek fast ohne invokedynamic auskommt –
#                das alte dx (dalvik-exchange) kann kein invokedynamic übersetzen.
#   ANDROID_ALL  android-all-15-robolectric-12650502.jar (Maven Central, org.robolectric:android-all)
#                als Ersatz für die android.jar von API 35
#   PROGUARD_CP  Klassenpfad von com.guardsquare:proguard-base:7.6.x samt Abhängigkeiten (mit ":" getrennt)
# Optional:
#   KEYSTORE     Signierschlüssel (wird angelegt, falls er fehlt). Für Updates denselben behalten.
#   OUT          Ausgabeordner (Standard: build/nosdk)
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT=${OUT:-$ROOT/build/nosdk}
: "${KOTLINC:?KOTLINC muss auf kotlinc 1.9.x zeigen}"
: "${ANDROID_ALL:?ANDROID_ALL muss auf android-all-*.jar zeigen}"
: "${PROGUARD_CP:?PROGUARD_CP muss den Klassenpfad von ProGuard enthalten}"
PLATFORM_JAR=${PLATFORM_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
KEYSTORE=${KEYSTORE:-$OUT/debug.jks}
JAVA_HOME=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}
STDLIB="$(dirname "$(readlink -f "$KOTLINC")")/../lib/kotlin-stdlib.jar"

PACKAGE=io.riemer.syncspeaker
MIN_SDK=26
TARGET_SDK=35
VERSION_CODE=1
VERSION_NAME=0.1

rm -rf "$OUT/classes" "$OUT"/*.apk "$OUT"/*.dex "$OUT"/*.jar
mkdir -p "$OUT/classes"

echo "1/5 Kotlin kompilieren"
find "$ROOT/app/src/main/java" -name '*.kt' > "$OUT/sources.txt"
"$KOTLINC" -jvm-target 1.8 -Xlambdas=class -Xsam-conversions=class -no-reflect -nowarn \
    -classpath "$ANDROID_ALL" -d "$OUT/classes" @"$OUT/sources.txt"

echo "2/5 Ungenutzte Teile der Kotlin-Bibliothek entfernen (ProGuard)"
cat > "$OUT/proguard.pro" <<EOF
-injars $OUT/classes
-injars $STDLIB(!META-INF/**)
-outjars $OUT/app.jar
-libraryjars $ANDROID_ALL
-libraryjars $JAVA_HOME/jmods/java.base.jmod(!**.jar;!module-info.class)
-dontobfuscate
-dontoptimize
-dontwarn **
-ignorewarnings
-keep class $PACKAGE.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
EOF
java -cp "$PROGUARD_CP" proguard.ProGuard @"$OUT/proguard.pro" > "$OUT/proguard.log"

# ART kennt den LambdaMetafactory nicht: Es darf kein invokedynamic übrig bleiben.
mkdir -p "$OUT/check" && (cd "$OUT/check" && unzip -q -o ../app.jar)
INDY=$(find "$OUT/check" -name '*.class' -print0 | xargs -0 javap -c -p 2>/dev/null | grep -c invokedynamic || true)
rm -rf "$OUT/check"
if [ "$INDY" != "0" ]; then echo "Fehler: $INDY invokedynamic-Aufrufe im Bytecode" >&2; exit 1; fi

echo "3/5 DEX erzeugen"
dalvik-exchange --dex --min-sdk-version=$MIN_SDK --output="$OUT/classes.dex" "$OUT/app.jar"

echo "4/5 APK packen"
# Bei Gradle kommt der Paketname aus "namespace"; aapt braucht ihn im Manifest.
sed "s#<manifest #<manifest package=\"$PACKAGE\" #" "$ROOT/app/src/main/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
aapt package -f -M "$OUT/AndroidManifest.xml" -S "$ROOT/app/src/main/res" -I "$PLATFORM_JAR" \
    --min-sdk-version $MIN_SDK --target-sdk-version $TARGET_SDK \
    --version-code $VERSION_CODE --version-name $VERSION_NAME -F "$OUT/unsigned.apk"
(cd "$OUT" && aapt add unsigned.apk classes.dex > /dev/null)
zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "5/5 Signieren"
if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android -alias syncspeaker \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=SyncSpeaker Prototyp" > /dev/null 2>&1
fi
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --min-sdk-version $MIN_SDK --out "$OUT/SyncSpeaker.apk" "$OUT/aligned.apk"
rm -f "$OUT/unsigned.apk" "$OUT/aligned.apk" "$OUT/SyncSpeaker.apk.idsig"
apksigner verify "$OUT/SyncSpeaker.apk"
echo "Fertig: $OUT/SyncSpeaker.apk"
