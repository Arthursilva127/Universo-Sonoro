# Universo Sonoro

Reprodutor de músicas **100% offline** com calculadora básica e científica
integrada, para Android. Sem anúncios, sem conta e sem coleta de dados:
o aplicativo não tem permissão de internet e tudo fica no seu aparelho.

## Recursos

- Toca as músicas do aparelho em primeiro e segundo plano, com controles
  e capa do álbum na notificação e suporte a fones Bluetooth
- Biblioteca com capas, favoritos, playlists, busca e ordenação
- Repetir faixa, repetir tudo, aleatório, equalizador, velocidade de
  reprodução e timer para dormir
- Continua de onde parou ao reabrir (sempre pausado, esperando o seu play)
- Compartilhar músicas em mp3
- Calculadora básica e científica sem parar a música
- Interface em português, temas claro e escuro

## Privacidade

O Universo Sonoro não coleta, não envia e não compartilha nenhuma
informação pessoal. Não há anúncios, rastreadores nem conta de usuário.
As músicas e configurações ficam somente no aparelho.

## Como compilar

Requer JDK 17+ e o Android SDK com `platforms;android-36` e
`build-tools;34.0.0` (instale com o `sdkmanager`). O build não usa
Gradle: é só `aapt2` + `javac` + `d8` + `zipalign`, pelo script
[`build.sh`](build.sh).

```bash
export ANDROID_HOME=/caminho/do/android-sdk
./build.sh
# gera build/universo-sonoro-unsigned.apk
```

Para assinar com a sua própria chave, defina `KEYSTORE`, `KS_PASS` e
`KEY_PASS` no ambiente antes de rodar o script (veja os comentários no
início do `build.sh`). Nenhuma senha fica neste repositório.

## Estrutura

- `src/` — código Java (atividade principal, serviço de reprodução e
  provedor de compartilhamento)
- `index.html` — interface do player e da calculadora (a cópia em
  `assets/` é a que vai dentro do APK)
- `res/` — recursos Android (ícones, splash, estilos)
- `images/` — imagens do build (ícones e splash) em base64; o
  `build.sh` decodifica para os caminhos originais antes de compilar,
  byte a byte idênticas (hashes em `images/SHA256SUMS.txt`)
- `fastlane/` — textos da ficha nas lojas (título, descrições,
  changelog); as imagens da ficha acompanham os metadados da loja

## Licença

Software livre sob a [GNU General Public License v3.0](LICENSE).

Desenvolvido por Arthur Silva Moreira.
