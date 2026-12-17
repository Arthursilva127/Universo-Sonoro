#!/bin/bash
# Universo Sonoro — build sem Gradle, só com o Android SDK (aapt2, d8,
# zipalign, apksigner) e um JDK 17+.
#
# Uso:
#   export ANDROID_HOME=/caminho/do/android-sdk   (ou ANDROID_SDK_ROOT)
#   ./build.sh
#
# Gera build/universo-sonoro-unsigned.apk (alinhado, sem assinatura).
# Para assinar com a sua chave, defina KEYSTORE, KS_PASS e KEY_PASS no
# ambiente (nunca grave senhas neste repositório):
#   KEYSTORE=/caminho/chave.keystore KS_PASS=... KEY_PASS=... ./build.sh
# e o resultado assinado sai em build/universo-sonoro.apk.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  echo "Defina ANDROID_HOME (ou ANDROID_SDK_ROOT) apontando para o Android SDK." >&2
  exit 1
fi

# build-tools: prefere 34.0.0; senão a maior versão instalada
if [ -d "$SDK/build-tools/34.0.0" ]; then
  BT="$SDK/build-tools/34.0.0"
else
  BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
fi
# plataforma: prefere android-36; senão a maior instalada
if [ -f "$SDK/platforms/android-36/android.jar" ]; then
  ANDROID_JAR="$SDK/platforms/android-36/android.jar"
else
  ANDROID_JAR="$(ls "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)"
fi
echo "build-tools: $BT"
echo "android.jar: $ANDROID_JAR"

VERSION_CODE=39
VERSION_NAME="2.0"

# Imagens do build (ícones/splash) ficam em images/*.b64 e são
# decodificadas para os caminhos originais, byte a byte idênticas
# (confira com: sha256sum -c images/SHA256SUMS.txt)
for f in $(find images -name '*.b64' | sort); do
  dest="${f#images/}"
  dest="${dest%.b64}"
  mkdir -p "$(dirname "$dest")"
  base64 -d "$f" > "$dest"
done
if command -v sha256sum >/dev/null 2>&1; then
  sha256sum -c images/SHA256SUMS.txt >/dev/null
  echo "Imagens decodificadas e conferidas (SHA-256 OK)"
fi

# O index.html da raiz é a fonte; a cópia em assets/ vai dentro do APK
cp index.html assets/index.html

BUILD=build
rm -rf "$BUILD"
mkdir -p "$BUILD/obj" "$BUILD/dex" "$BUILD/gen" "$BUILD/res-compiled"

# 1. Compila os recursos
"$BT/aapt2" compile --dir res -o "$BUILD/res-compiled/compiled.zip"

# 2. Linka o APK (sem dex ainda) e gera o R.java
"$BT/aapt2" link -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --java "$BUILD/gen" \
  -A assets \
  -o "$BUILD/app-unsigned.apk" \
  "$BUILD/res-compiled/compiled.zip"

# 3. Compila o Java (com o R.java gerado no sourcepath)
javac -encoding UTF-8 -source 11 -target 11 -nowarn -cp "$ANDROID_JAR" \
  -sourcepath "$BUILD/gen" -d "$BUILD/obj" \
  $(find src -name '*.java')

# 4. DEX
"$BT/d8" --lib "$ANDROID_JAR" --output "$BUILD/dex" $(find "$BUILD/obj" -name '*.class')

# 5. Adiciona o classes.dex ao APK
(cd "$BUILD/dex" && zip -q -j ../app-unsigned.apk classes.dex)

# 6. Alinha (zipalign) — resultado sem assinatura, como o F-Droid espera
"$BT/zipalign" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/universo-sonoro-unsigned.apk"
echo "APK sem assinatura: $BUILD/universo-sonoro-unsigned.apk"

# 7. Assinatura opcional com a chave do desenvolvedor (via ambiente)
if [ -n "${KEYSTORE:-}" ]; then
  "$BT/apksigner" sign --ks "$KEYSTORE" \
    --ks-pass "pass:${KS_PASS:?defina KS_PASS}" \
    --key-pass "pass:${KEY_PASS:?defina KEY_PASS}" \
    --out "$BUILD/universo-sonoro.apk" "$BUILD/universo-sonoro-unsigned.apk"
  echo "APK assinado: $BUILD/universo-sonoro.apk"
fi
