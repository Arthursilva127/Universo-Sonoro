package com.arthur.universosonoro;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;

/**
 * Universo Sonoro v5 (1.4) — WebView wrapper, 100% offline.
 * No INTERNET permission. Music keeps playing while the app is minimized
 * via PlaybackService (foreground service + MediaSession notification),
 * driven by the JS bridge (AndroidPlayer.onState) and window.__nativeCmd.
 * A sessão fica viva enquanto houver faixa carregada (tocando ou pausada);
 * só some com Parar explícito ou ao fechar o app. No wake lock; o serviço
 * só roda enquanto houver uma sessão ativa.
 * v7: capa maior/direita no app + capa na notificacao/tela de bloqueio
 * (ver PlaybackService) + quadrado azul ao tocar: alem do CSS, o WebView
 * tem o destaque de foco padrao do Android desativado abaixo.
 * v8: compartilhar músicas — ponte AndroidShare + ShareProvider: a página
 * envia o arquivo da música em pedaços (base64) para a pasta de cache
 * do app e o Android abre o WhatsApp com o arquivo em anexo.
 * v13: só o WhatsApp aparece como opção de compartilhamento.
 * v6: permissões da 1ª abertura (tela na página + ponte AndroidPerms):
 * 1º segundo plano (notificações), 2º fotos/galeria, 3º arquivos/músicas.
 * Sem pedir nada sozinho ao abrir. Sem permissão de câmera/microfone
 * (o player não grava nada). Sem botões de download: o
 * DownloadListener e o BlobSaver foram removidos. As bordas do sistema
 * (status e navegação) são aplicadas como padding do CONTAINER, não do
 * WebView — padding direto no WebView não move a página.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERM_BACKGROUND = 200;
    private static final int REQ_PERM_IMAGES = 201;
    private static final int REQ_PERM_FILES = 202;
    private static final int REQ_FILE_CHOOSER = 101;

    private static final String APP_LABEL = "Universo Sonoro";

    private static WeakReference<MainActivity> instanceRef;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instanceRef = new WeakReference<>(this);

        webView = new WebView(this);

        // v38: o renderer do WebView NAO pode ser rebaixado/congelado
        // quando o app sai da tela. No padrao, o Android pode baixar a
        // prioridade (e ate matar) o processo da pagina em segundo
        // plano/tela apagada — os timers do JS param, o watchdog morre
        // e o loop (repetir uma/todas) corta no fim da faixa, pior com
        // fone Bluetooth. Prioridade importante + nao dispensar fora
        // da tela mantem a pagina viva enquanto houver sessao.
        if (Build.VERSION.SDK_INT >= 26) {
            webView.setRendererPriorityPolicy(
                    WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }

        // v20: sem o brilho de rolagem do WebView (efeito de "página web").
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        // v7: quadrado azul ao tocar — o CSS (-webkit-tap-highlight-color /
        // outline:none) ja existia no Camera Simples v6 e o quadrado
        // continuava aparecendo, porque a causa restante e o destaque de
        // foco padrao que o proprio Android desenha ao redor do WebView
        // quando ele ganha foco no toque. Desliga-lo aqui resolve na raiz.
        // API 26+ (minSdk e 24), por isso o guarda de versao.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            webView.setDefaultFocusHighlightEnabled(false);
        }

        // v5: com targetSdk 35 o app abre em edge-to-edge. O padding aplicado
        // DIRETO no WebView (v2.1/v3/v4) NÃO move a página — o WebView ignora
        // o próprio padding ao desenhar o conteúdo — por isso o cabeçalho
        // continuava sob a barra de status e o menu inferior ficava atrás
        // dos botões do sistema. A correção é aplicar as bordas do sistema
        // como padding do CONTAINER (FrameLayout): o padding do container
        // desloca de verdade o retângulo do WebView para baixo da barra de
        // status e para cima da barra de navegação.
        final FrameLayout root = new FrameLayout(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                applySystemBarsPadding(v, insets);
                return insets;
            }
        });
        // Cobre o caso de os insets não chegarem pelo listener: aplica de
        // novo após o primeiro layout, lendo os insets da janela.
        root.post(new Runnable() {
            @Override
            public void run() {
                WindowInsets insets = root.getRootWindowInsets();
                if (insets != null) applySystemBarsPadding(root, insets);
            }
        });
        root.requestApplyInsets();

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // v20: setDatabasePath removido — obsoleto desde a API 19 e sem efeito.
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);

        webView.addJavascriptInterface(new PlayerBridge(), "AndroidPlayer");
        webView.addJavascriptInterface(new PermBridge(), "AndroidPerms");
        webView.addJavascriptInterface(new ShareBridge(), "AndroidShare");

        webView.setWebViewClient(new WebViewClient());

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // v5: o player não usa câmera nem microfone (não grava nada),
                // então nenhuma permissão de mídia da página é concedida.
                request.deny();
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                String[] types = params.getAcceptTypes();
                String type = (types != null && types.length > 0 && types[0] != null
                        && !types[0].isEmpty()) ? types[0] : "*/*";
                intent.setType(type);
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                startActivityForResult(Intent.createChooser(intent, "Escolher arquivo"),
                        REQ_FILE_CHOOSER);
                return true;
            }
        });

        // v5: sem botões de download no app — não há DownloadListener.

        // v6: nada de pedir permissão sozinho ao abrir. A tela de
        // permissões da primeira abertura (na página) pede cada uma na
        // ordem — 1º segundo plano, 2º fotos, 3º arquivos — pela ponte
        // AndroidPerms, e o usuário pode mudar depois em "Permissões do app".
        webView.loadUrl("file:///android_asset/index.html");
    }

    /** Aplica as bordas do sistema (status e navegação) como padding do container. */
    private void applySystemBarsPadding(View v, WindowInsets insets) {
        int top = insets.getSystemWindowInsetTop();
        int bottom = insets.getSystemWindowInsetBottom();
        // Se o sistema reportar 0 (insets ainda não entregues), usa a altura
        // das barras medida pelos recursos do sistema.
        if (top <= 0) top = systemBarHeight("status_bar_height");
        if (bottom <= 0) bottom = systemBarHeight("navigation_bar_height");
        if (v.getPaddingTop() != top || v.getPaddingBottom() != bottom) {
            v.setPadding(0, top, 0, bottom);
        }
    }

    private int systemBarHeight(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    /** Called by PlaybackService when the user taps a notification button. */
    public static void dispatchCommand(String cmd) {
        MainActivity a = instanceRef != null ? instanceRef.get() : null;
        if (a == null || a.webView == null) return;
        final String js = "window.__nativeCmd && window.__nativeCmd('" + cmd + "')";
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (a.webView != null) a.webView.evaluateJavascript(js, null);
            }
        });
    }

    private void updatePlaybackService(String title, String artist, boolean playing,
                                       boolean sessionOn, String album,
                                       long positionMs, long durationMs,
                                       int shuffleOn, int repeatMode, double speed) {
        if (sessionOn) {
            // Sessão ativa (faixa carregada, tocando OU pausada): o serviço
            // fica vivo e a notificação continua visível, com Tocar/Pausar.
            Intent i = new Intent(this, PlaybackService.class);
            i.setAction(PlaybackService.ACTION_UPDATE);
            i.putExtra(PlaybackService.EXTRA_TITLE, title == null ? "" : title);
            i.putExtra(PlaybackService.EXTRA_ARTIST, artist == null ? "" : artist);
            i.putExtra(PlaybackService.EXTRA_ALBUM, album == null ? "" : album);
            i.putExtra(PlaybackService.EXTRA_PLAYING, playing);
            i.putExtra(PlaybackService.EXTRA_SESSION, true);
            i.putExtra(PlaybackService.EXTRA_POSITION, positionMs);
            i.putExtra(PlaybackService.EXTRA_DURATION, durationMs);
            i.putExtra(PlaybackService.EXTRA_SHUFFLE, shuffleOn);
            i.putExtra(PlaybackService.EXTRA_REPEAT, repeatMode);
            i.putExtra(PlaybackService.EXTRA_SPEED, (float) speed);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } else {
            // Sem sessão (nenhuma faixa ou Parar explícito): some a notificação.
            stopService(new Intent(this, PlaybackService.class));
        }
    }

    private boolean hasPerm(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    /** Permissões de mídia de cada grupo da tela de 1ª abertura. */
    private String[] mediaPermissions(String group) {
        if (Build.VERSION.SDK_INT >= 33) {
            if ("images".equals(group)) {
                return new String[]{Manifest.permission.READ_MEDIA_IMAGES};
            }
            return new String[]{Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.READ_MEDIA_VIDEO};
        }
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private void dispatchPermResult(final String key, final boolean granted) {
        if (webView == null) return;
        final String js = "window.__permResult && window.__permResult('" + key + "', "
                + (granted ? "true" : "false") + ")";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) webView.evaluateJavascript(js, null);
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        String key = null;
        if (requestCode == REQ_PERM_BACKGROUND) key = "background";
        else if (requestCode == REQ_PERM_IMAGES) key = "images";
        else if (requestCode == REQ_PERM_FILES) key = "files";
        if (key == null) return;
        boolean granted = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) granted = false;
        }
        dispatchPermResult(key, granted);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    results = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        results[i] = clip.getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        stopService(new Intent(this, PlaybackService.class));
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    /** JS -> native: the WebView reports track + playback state. */
    public class PlayerBridge {
        @JavascriptInterface
        public void onState(final String title, final String artist, final boolean playing,
                            final boolean sessionOn, final String album,
                            final long positionMs, final long durationMs,
                            final int shuffleOn, final int repeatMode,
                            final double speed) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    updatePlaybackService(title, artist, playing, sessionOn, album,
                            positionMs, durationMs, shuffleOn, repeatMode, speed);
                }
            });
        }

        /**
         * JS -> native (v29): posição atual a cada ~1s enquanto toca,
         * para a linhazinha da notificação/controles do sistema
         * acompanhar a música (inclusive na virada do loop). Leve:
         * só atualiza o PlaybackState, sem remontar a notificação.
         */
        @JavascriptInterface
        public void onPosition(final long positionMs, final boolean playing,
                               final double speed) {
            PlaybackService.updatePosition(positionMs, playing, (float) speed);
        }

    /** JS -> native: capa da faixa (data URL JPEG reduzido) p/ notificação e Bluetooth. */
    @JavascriptInterface
    public void onCover(final String dataUrl) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    PlaybackService.setArtFromDataUrl(dataUrl);
                }
            });
        }
    }

    /** JS -> native: tela de permissões da 1ª abertura (v6). */
    public class PermBridge {
        /** Estado atual das 3 permissões, como JSON, para a página. */
        @JavascriptInterface
        public String statusJson() {
            boolean bg = Build.VERSION.SDK_INT < 33
                    || hasPerm(Manifest.permission.POST_NOTIFICATIONS);
            boolean img = hasPerm(mediaPermissions("images")[0]);
            String[] files = mediaPermissions("files");
            boolean fil = true;
            for (String p : files) {
                if (!hasPerm(p)) fil = false;
            }
            return "{\"background\":" + bg + ",\"images\":" + img
                    + ",\"files\":" + fil + "}";
        }

        /** Pede um grupo de permissões (diálogo do sistema). */
        @JavascriptInterface
        public void request(final String key) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if ("background".equals(key)) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            requestPermissions(
                                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                                    REQ_PERM_BACKGROUND);
                        } else {
                            dispatchPermResult("background", true);
                        }
                    } else if ("images".equals(key)) {
                        requestPermissions(mediaPermissions("images"), REQ_PERM_IMAGES);
                    } else if ("files".equals(key)) {
                        requestPermissions(mediaPermissions("files"), REQ_PERM_FILES);
                    }
                }
            });
        }

        /** Abre as configurações do app no sistema. */
        @JavascriptInterface
        public void openSettings() {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        }
    }

    /** JS -> native: compartilhar músicas (v8, só WhatsApp desde a v13;
     *  várias músicas de uma vez desde a v14, com ACTION_SEND_MULTIPLE).
     * A página envia o arquivo da música em pedaços base64 (begin/chunk)
     * e o finish() abre o WhatsApp com o arquivo em anexo via
     * ShareProvider. O Android não deixa limitar o seletor de
     * compartilhamento padrão a alguns apps, por isso a página mostra
     * só o WhatsApp e o Intent vai direto com setPackage() para ele. */
    public class ShareBridge {
        private static final String PKG_WHATSAPP = "com.whatsapp";

        private File shareFile;
        private FileOutputStream shareOut;
        private String shareName;
        private String shareMime;
        /* v14: envio de várias músicas — URIs acumuladas até o finishMulti(). */
        private final ArrayList<Uri> multiUris = new ArrayList<Uri>();
        private String multiMime;

        private boolean isInstalled(String pkg) {
            try {
                getPackageManager().getPackageInfo(pkg, 0);
                return true;
            } catch (PackageManager.NameNotFoundException e) {
                return false;
            }
        }

        /** O pacote real que vai receber o arquivo. Devolve null quando
         *  o WhatsApp não consegue receber um envio de áudio. */
        private String resolveTarget(String pkg) {
            try {
                Intent probe = new Intent(Intent.ACTION_SEND);
                probe.setType(shareMime == null ? "audio/mpeg" : shareMime);
                probe.setPackage(pkg);
                if (!getPackageManager()
                        .queryIntentActivities(probe,
                                PackageManager.MATCH_DEFAULT_ONLY).isEmpty()) {
                    return pkg;
                }
            } catch (Exception ignored) {
            }
            return null;
        }

        /** Se o WhatsApp está instalado, em JSON. Mantido para
         *  compatibilidade — a tela não desabilita mais nenhum botão
         *  por causa dele (v10): o botão fica sempre ativo. */
        @JavascriptInterface
        public String availableJson() {
            return "{\"whatsapp\":" + isInstalled(PKG_WHATSAPP) + "}";
        }

        private String sanitizeFileName(String name, String mime) {
            if (name == null || name.isEmpty()) name = "musica";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (Character.isLetterOrDigit(c) || c == '.' || c == '-'
                        || c == '_' || c == ' ' || c == '(' || c == ')') {
                    sb.append(c);
                }
            }
            String safe = sb.toString().trim();
            if (safe.isEmpty()) safe = "musica";
            if (safe.indexOf('.') < 0) safe += extForMime(mime);
            return safe;
        }

        private String extForMime(String mime) {
            if (mime == null) return ".mp3";
            String m = mime.toLowerCase();
            if (m.contains("wav")) return ".wav";
            if (m.contains("flac")) return ".flac";
            if (m.contains("ogg") || m.contains("opus")) return ".ogg";
            if (m.contains("mp4") || m.contains("m4a")) return ".m4a";
            return ".mp3";
        }

        /** Começa o envio: cria o arquivo na pasta de cache do app.
         *  v14: se já existir um arquivo com o mesmo nome (ex.: duas
         *  músicas com o mesmo nome num envio múltiplo), usa " (2)",
         *  " (3)"… para não sobrescrever o anterior. */
        @JavascriptInterface
        public synchronized boolean begin(String fileName, String mime) {
            try {
                cancelInternal();
                File dir = new File(getCacheDir(), "shared");
                if (!dir.exists()) dir.mkdirs();
                shareName = sanitizeFileName(fileName, mime);
                shareMime = (mime == null || mime.isEmpty()) ? "audio/mpeg" : mime;
                shareFile = new File(dir, shareName);
                int n = 2;
                while (shareFile.exists()) {
                    int dot = shareName.lastIndexOf('.');
                    String stem = dot > 0 ? shareName.substring(0, dot) : shareName;
                    String ext = dot > 0 ? shareName.substring(dot) : "";
                    shareName = stem + " (" + n + ")" + ext;
                    shareFile = new File(dir, shareName);
                    n++;
                }
                shareOut = new FileOutputStream(shareFile);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Um pedaço do arquivo, em base64. */
        @JavascriptInterface
        public synchronized boolean chunk(String b64) {
            try {
                if (shareOut == null || b64 == null) return false;
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                shareOut.write(bytes);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Termina o envio e abre o WhatsApp com o arquivo em anexo.
         *  Só o WhatsApp pode receber (v13): se ele não puder receber
         *  o arquivo, devolve false e a página avisa — o seletor do
         *  sistema nunca é aberto, então o arquivo só vai para o
         *  WhatsApp. */
        @JavascriptInterface
        public synchronized boolean finish(final String pkg) {
            try {
                if (shareOut != null) {
                    shareOut.flush();
                    shareOut.close();
                    shareOut = null;
                }
                if (shareFile == null || !shareFile.exists()
                        || shareFile.length() == 0) return false;
                if (!PKG_WHATSAPP.equals(pkg)) return false;
                final Uri uri = new Uri.Builder()
                        .scheme("content")
                        .authority(getPackageName() + ".fileprovider")
                        .appendPath(shareName)
                        .build();
                final String target = resolveTarget(pkg);
                if (target == null) return false;
                final Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(shareMime);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.putExtra(Intent.EXTRA_TEXT, shareName);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setPackage(target);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        startActivity(send);
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Cancela um envio em andamento e apaga o arquivo parcial. */
        @JavascriptInterface
        public synchronized void cancel() {
            cancelInternal();
            multiUris.clear();
        }

        /** v14: começa um envio de várias músicas — limpa a lista. */
        @JavascriptInterface
        public synchronized boolean beginMulti() {
            cancelInternal();
            multiUris.clear();
            multiMime = null;
            return true;
        }

        /** v14: termina um arquivo do envio múltiplo e guarda o URI
         *  dele na lista (o arquivo fica no cache até o finishMulti). */
        @JavascriptInterface
        public synchronized boolean finishFile() {
            try {
                if (shareOut != null) {
                    shareOut.flush();
                    shareOut.close();
                    shareOut = null;
                }
                if (shareFile == null || !shareFile.exists()
                        || shareFile.length() == 0) return false;
                Uri uri = new Uri.Builder()
                        .scheme("content")
                        .authority(getPackageName() + ".fileprovider")
                        .appendPath(shareName)
                        .build();
                multiUris.add(uri);
                if (multiMime == null) multiMime = shareMime;
                shareFile = null;
                shareName = null;
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** v14: envia todas as músicas acumuladas de uma vez, só para
         *  o WhatsApp (ACTION_SEND_MULTIPLE). Se ele não puder receber,
         *  devolve false e a página avisa — o seletor do sistema nunca
         *  é aberto. */
        @JavascriptInterface
        public synchronized boolean finishMulti(final String pkg) {
            try {
                if (shareOut != null) {
                    shareOut.flush();
                    shareOut.close();
                    shareOut = null;
                }
                if (multiUris.isEmpty()) return false;
                if (!PKG_WHATSAPP.equals(pkg)) return false;
                Intent probe = new Intent(Intent.ACTION_SEND_MULTIPLE);
                probe.setType("audio/*");
                probe.setPackage(pkg);
                if (getPackageManager()
                        .queryIntentActivities(probe,
                                PackageManager.MATCH_DEFAULT_ONLY).isEmpty()) {
                    return false;
                }
                final ArrayList<Uri> uris = new ArrayList<Uri>(multiUris);
                multiUris.clear();
                final Intent send = new Intent(Intent.ACTION_SEND_MULTIPLE);
                send.setType("audio/*");
                send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setPackage(pkg);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        startActivity(send);
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        private void cancelInternal() {
            try {
                if (shareOut != null) {
                    shareOut.close();
                    shareOut = null;
                }
            } catch (Exception ignored) {
            }
            if (shareFile != null) {
                shareFile.delete();
                shareFile = null;
            }
        }
    }
}
