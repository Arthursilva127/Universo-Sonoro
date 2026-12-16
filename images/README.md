# Imagens do aplicativo (base64)

As imagens usadas na compilação (ícones e splash) ficam aqui codificadas
em base64, espelhando o caminho de destino: por exemplo,
`images/res/mipmap-hdpi/ic_launcher.png.b64` é decodificado pelo
`build.sh` para `res/mipmap-hdpi/ic_launcher.png` antes de compilar.

Isso mantém o repositório 100% em texto e o build reproduzível a partir
do fonte. Os arquivos decodificados são byte a byte idênticos aos
originais da versão 2.0 — confira com `sha256sum -c images/SHA256SUMS.txt`
depois de rodar o `build.sh`.
