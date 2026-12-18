package com.arthur.universosonoro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.MediaMetadata;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.KeyEvent;
import java.lang.ref.WeakReference;

/**
 * Universo Sonoro v4 (1.3) — foreground service + MediaSession.
 *
 * A sessão fica viva enquanto houver uma faixa carregada (tocando OU
 * pausada). Pausar NÃO fecha a notificação: ela continua na barra de
 * notificações em estado pausado, com o botão Tocar para retomar.
 * A notificação só some com Parar explícito (botão na notificação ou
 * no app) ou quando o app é fechado.
 *
 * v7 — capa na notificação/tela de bloqueio: o serviço agora se atualiza
 * SOZINHO quando a arte chega (refreshArt): antes, a arte chegava DEPOIS
 * de a notificação já ter sido montada sem ela e nada a remontava.
 * A arte também vai para ALBUM_ART + DISPLAY_ICON + ART (a tela de
 * bloqueio / controles do sistema Android 13+ lêem DISPLAY_ICON).
 *
 * Controles via MediaSession (notificação, tela de bloqueio, fone
 * Bluetooth de qualquer versão): play, pause, play/pause (toque no
 * fone), next, previous, seekTo, fast-forward, rewind, shuffle,
 * repeat, stop — com PlaybackState completo (posição, velocidade
 * real e todas as ações) e metadados completos (título, artista,
 * álbum, duração, capa) p/ o aparelho Bluetooth mostrar certo.
 * Foco de áudio: quem pede/segura o foco é o próprio WebView
 * (Chromium), dono do elemento <audio> — ele pausa numa ligação ou
 * quando outro app assume, reduz o volume (duck) e retoma sozinho
 * após perda temporária; o JS reconcilia a tela pelos eventos
 * play/pause do elemento. O serviço NÃO pede foco: na v25 ele
 * passou a pedir com atributos USAGE_MEDIA e virou um segundo dono
 * do foco no mesmo app — cada pedido roubava o foco do WebView (e
 * vice-versa), e a música pausava sozinha ao selecionar/trocar de
 * faixa. v37: desconexao do Bluetooth que tocava
 * (ACTION_AUDIO_BECOMING_NOISY) PAUSA de verdade ("noisy"), para a
 * musica nao continuar no alto-falante; so mantem tocando
 * ("noisy-keep") se outro Bluetooth restar como saida. O artefato de
 * 'pause' no fim da faixa continua sem matar o loop (v36, no JS).
 * Botão do fone Bluetooth: 1 toque = tocar/pausar, 2 toques = próxima,
 * 3 toques = anterior (janela de 350 ms); teclas explícitas de mídia
 * (play, pause, next, previous, stop, avançar, voltar) também são
 * tratadas, inclusive segurar avançar/voltar (repetição da tecla).
 * Toque longo no fone é mapeado pelo próprio aparelho (assistente/
 * volume) e não chega como tecla de mídia — nada a fazer aqui.
 *
 * Sem wake lock, sem polling, sem rede.
 */
public class PlaybackService extends Service {

    public static final String ACTION_UPDATE = "com.arthur.universosonoro.UPDATE";
    public static final String ACTION_PLAY = "com.arthur.universosonoro.PLAY";
    public static final String ACTION_PAUSE = "com.arthur.universosonoro.PAUSE";
    public static final String ACTION_NEXT = "com.arthur.universosonoro.NEXT";
    public static final String ACTION_PREV = "com.arthur.universosonoro.PREV";
    public static final String ACTION_STOP = "com.arthur.universosonoro.STOP";

    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ALBUM = "album";
    public static final String EXTRA_PLAYING = "playing";
    public static final String EXTRA_SESSION = "sessionOn";
    public static final String EXTRA_POSITION = "positionMs";
    public static final String EXTRA_DURATION = "durationMs";
    public static final String EXTRA_SHUFFLE = "shuffleOn";
    public static final String EXTRA_REPEAT = "repeatMode";
    public static final String EXTRA_SPEED = "speed";

    private static final String CHANNEL_ID = "universo_sonoro_playback";
    private static final int NOTIF_ID = 1;

    private static String currentTitle = "Universo Sonoro";
    private static String currentArtist = "";
    private static String currentAlbum = "";
    private static boolean currentPlaying = false;
    private static boolean currentSession = false;
    private static long currentPositionMs = 0;
    private static long currentDurationMs = 0;
    private static int currentShuffle = 0;
    private static int currentRepeat = 0;
    private static float currentSpeed = 1.0f;
    private static Bitmap currentArt = null;
    private static WeakReference<PlaybackService> instanceRef;

    // v31: ancora de posicao p/ o ticker nativo. O JS pode ser
    // estrangulado/congelado em segundo plano (timeupdate para de
    // chegar) e a linhazinha da notificacao congelava. O servico
    // extrapola a posicao a partir da ultima ancora enviada pelo JS
    // (fonte da verdade) e republica o PlaybackState a cada 500ms
    // enquanto toca, com virada (wrap) na duracao no repetir-esta-faixa.
    private static long anchorPositionMs = 0;
    private static long anchorTimeMs = 0; // SystemClock.elapsedRealtime()
    // v36: watchdog nativo — ultimo sinal de posicao do JS e ultimo aviso.
    private static long lastJsReportMs = 0;
    private static long lastWatchdogMs = 0;
    // v38: ultima posicao reportada pelo JS e quando ela avancou —
    // detecta JS mudo OU posicao congelada (elemento travado).
    private static long lastJsPosMs = -1;
    private static long lastJsPosAdvanceMs = 0;
    private static int lastMediaKeyCode = -1;
    private static long lastMediaKeyMs = 0;

    private static void reanchor() {
        anchorPositionMs = Math.max(0, currentPositionMs);
        anchorTimeMs = SystemClock.elapsedRealtime();
    }

    /** Posicao extrapolada agora (ms), com wrap no repetir-esta-faixa. */
    private static long extrapolatedPositionMs() {
        if (!currentPlaying) return Math.max(0, currentPositionMs);
        long elapsed = SystemClock.elapsedRealtime() - anchorTimeMs;
        if (elapsed < 0) elapsed = 0;
        long pos = anchorPositionMs + (long) (elapsed * currentSpeed);
        if (currentDurationMs > 0) {
            if (currentRepeat == 2) {
                pos = pos % currentDurationMs;
            } else if (pos > currentDurationMs) {
                pos = currentDurationMs;
            }
        }
        return Math.max(0, pos);
    }

    private MediaSession mediaSession;
    private BroadcastReceiver noisyReceiver;

    // Contagem de toques no botão do fone Bluetooth (1=play/pause, 2=next, 3=prev).
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int mediaPressCount = 0;
    private final Runnable mediaPressFlush = new Runnable() {
        @Override
        public void run() {
            int n = mediaPressCount;
            mediaPressCount = 0;
            if (n == 1) {
                MainActivity.dispatchCommand("toggle");
            } else if (n == 2) {
                MainActivity.dispatchCommand("next");
            } else if (n >= 3) {
                MainActivity.dispatchCommand("prev");
            }
        }
    };

    // v31: ticker nativo de sincronizacao da notificacao (500ms).
    private final Runnable positionTicker = new Runnable() {
        @Override
        public void run() {
            try {
                if (currentSession && mediaSession != null) {
                    long before = currentPositionMs;
                    long pos = extrapolatedPositionMs();
                    currentPositionMs = pos;
                    // Virada do loop detectada no nativo: refresh completo
                    // (metadados + estado + notificacao) p/ a SystemUI
                    // redesenhar a linhazinha do inicio.
                    if (currentPlaying && currentRepeat == 2
                            && currentDurationMs > 0
                            && before - pos > currentDurationMs / 2) {
                        reanchor();
                        updateSessionAndNotification();
                    } else if (currentPlaying && currentDurationMs > 0
                            && pos >= currentDurationMs
                            && before < currentDurationMs) {
                        // v34: chegou ao fim da faixa (repetir tudo/sem
                        // repetir): refresh completo p/ a SystemUI nao
                        // ficar com a linha presa no fim enquanto o JS
                        // troca/recomeca a faixa e manda o novo estado.
                        updateSessionAndNotification();
                    } else if (currentPlaying) {
                        mediaSession.setPlaybackState(buildPlaybackState());
                    }
                    // v38: watchdog nativo de verdade. Na v37 ele era
                    // cego no repetir-esta-faixa (repeat==2 excluido do
                    // pastEnd e a posicao extrapolada dava wrap) e so
                    // acordava apos 8s de silencio do JS, 1x a cada 5s:
                    // se os timers do JS estavam estrangulados (tela
                    // apagada/minimizado) e o 'ended' nao vinha no
                    // Bluetooth, ninguem repetia/avancava. Agora:
                    // - fim previsto pela ancora (SEM wrap, vale p/
                    //   repetir uma E repetir todas) + JS sem reportar
                    //   ha >2,5s => watchdog-end, repetindo a cada 3s
                    //   ate o JS voltar a reportar;
                    // - JS mudo ou posicao reportada congelada por
                    //   >4s tocando => watchdog-check a cada 3s.
                    // evaluateJavascript acorda a pagina mesmo com os
                    // timers estrangulados.
                    long nowMs = SystemClock.elapsedRealtime();
                    if (currentPlaying && currentDurationMs > 0
                            && nowMs - lastWatchdogMs > 3000) {
                        long rawPos = anchorPositionMs
                                + (long) ((nowMs - anchorTimeMs) * currentSpeed);
                        boolean pastEnd = anchorTimeMs > 0
                                && rawPos >= currentDurationMs + 1200
                                && lastJsReportMs > 0
                                && nowMs - lastJsReportMs > 2500;
                        boolean jsSilent = lastJsReportMs > 0
                                && nowMs - lastJsReportMs > 4000;
                        boolean posFrozen = lastJsPosAdvanceMs > 0
                                && nowMs - lastJsPosAdvanceMs > 4000
                                && lastJsReportMs > 0
                                && nowMs - lastJsReportMs <= 4000;
                        if (pastEnd) {
                            lastWatchdogMs = nowMs;
                            MainActivity.dispatchCommand("watchdog-end");
                        } else if (jsSilent || posFrozen) {
                            lastWatchdogMs = nowMs;
                            MainActivity.dispatchCommand("watchdog-check");
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            mainHandler.postDelayed(this, 500);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instanceRef = new WeakReference<>(this);
        createChannel();
        mediaSession = new MediaSession(this, "UniversoSonoro");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                MainActivity.dispatchCommand("play");
            }

            @Override
            public void onPause() {
                MainActivity.dispatchCommand("pause");
            }

            @Override
            public void onSkipToNext() {
                MainActivity.dispatchCommand("next");
            }

            @Override
            public void onSkipToPrevious() {
                MainActivity.dispatchCommand("prev");
            }

            @Override
            public void onStop() {
                MainActivity.dispatchCommand("stop");
            }

            @Override
            public void onSeekTo(long pos) {
                MainActivity.dispatchCommand("seek:" + pos);
            }

            @Override
            public void onFastForward() {
                MainActivity.dispatchCommand("ff");
            }

            @Override
            public void onRewind() {
                MainActivity.dispatchCommand("rw");
            }

            @Override
            public void onCustomAction(String action, Bundle extras) {
                // Ações personalizadas da MediaSession (aleatório/repetir):
                // o framework não tem onSetShuffleMode/onSetRepeatMode, então
                // expomos os dois controles como ações personalizadas.
                if ("shuffle".equals(action)) {
                    MainActivity.dispatchCommand("shuffle:toggle");
                } else if ("repeat".equals(action)) {
                    MainActivity.dispatchCommand("repeat:cycle");
                }
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                if (mediaButtonIntent == null) return false;
                KeyEvent event = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event == null) {
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }
                return handleMediaKey(event);
            }
        });
        // v25: receptor de botão de mídia + atividade da sessão — ajuda o
        // sistema/fone Bluetooth (inclusive modelos antigos) a entregar os
        // comandos p/ esta sessão e a abrir o app ao tocar nos controles.
        Intent mediaButton = new Intent(this, PlaybackService.class);
        mediaButton.setAction(Intent.ACTION_MEDIA_BUTTON);
        mediaSession.setMediaButtonReceiver(
                PendingIntent.getService(this, 10, mediaButton, pendingFlags()));
        Intent openApp = new Intent(this, MainActivity.class);
        openApp.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        mediaSession.setSessionActivity(
                PendingIntent.getActivity(this, 11, openApp, pendingFlags()));
        mediaSession.setActive(true);
        mainHandler.postDelayed(positionTicker, 500); // v31

        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // v37 (pedido do Arthur): o aparelho Bluetooth que estava
                // tocando desconectou. Se OUTRO Bluetooth continua como
                // saida de audio, a musica segue nele ("noisy-keep",
                // comportamento da v36). Se nenhum restou, PAUSA de
                // verdade ("noisy") para nao tocar de forma indevida no
                // alto-falante do celular. Na duvida, pausa (seguro).
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    MainActivity.dispatchCommand(
                            hasBluetoothOutput() ? "noisy-keep" : "noisy");
                }
            }
        };
        registerReceiver(noisyReceiver,
                new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    /**
     * v37: ainda existe uma saida de audio Bluetooth conectada (A2DP
     * classico ou LE Audio)? Usado no ACTION_AUDIO_BECOMING_NOISY para
     * decidir entre manter tocando no outro aparelho ou pausar. Sem
     * permissao nova: listar saidas de audio nao exige BLUETOOTH.
     * Qualquer erro retorna false (pausa — comportamento seguro).
     */
    private boolean hasBluetoothOutput() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLE_SPEAKER
                        || t == AudioDeviceInfo.TYPE_HEARING_AID) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * v25: trata todas as teclas de mídia que um fone Bluetooth (atual ou
     * antigo) pode enviar. Toque/toque duplo/triplo no botão principal
     * chegam como PLAY_PAUSE/HEADSETHOOK repetidos e são contados;
     * teclas explícitas vão direto p/ a função certa; segurar
     * avançar/voltar repete a tecla e continua pulando de 10 em 10 s.
     */
    private boolean handleMediaKey(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true; // consome o ACTION_UP das teclas tratadas
        }
        // v36: alguns aparelhos Bluetooth retransmitem a mesma tecla
        // explicita (play/pause/stop) em <300ms — conta uma vez so.
        int kc = event.getKeyCode();
        if (kc == KeyEvent.KEYCODE_MEDIA_PLAY
                || kc == KeyEvent.KEYCODE_MEDIA_PAUSE
                || kc == KeyEvent.KEYCODE_MEDIA_STOP) {
            long nowMs = SystemClock.elapsedRealtime();
            if (kc == lastMediaKeyCode && nowMs - lastMediaKeyMs < 300) {
                return true;
            }
            lastMediaKeyCode = kc;
            lastMediaKeyMs = nowMs;
        }
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (event.getRepeatCount() > 0) return true; // segurar não conta toque
                // Conta toques seguidos: 1 = tocar/pausar, 2 = próxima, 3+ = anterior.
                mediaPressCount++;
                mainHandler.removeCallbacks(mediaPressFlush);
                // v34: NAO remover o positionTicker aqui — uma linha
                // perdida fazia isso e a linhazinha da notificacao
                // congelava para sempre depois de um toque no fone.
                mainHandler.postDelayed(mediaPressFlush, 350);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                MainActivity.dispatchCommand("play");
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                MainActivity.dispatchCommand("pause");
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (event.getRepeatCount() == 0) {
                    MainActivity.dispatchCommand("next");
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (event.getRepeatCount() == 0) {
                    MainActivity.dispatchCommand("prev");
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                MainActivity.dispatchCommand("stop");
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_STEP_FORWARD:
                MainActivity.dispatchCommand("ff");
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD:
            case KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD:
                MainActivity.dispatchCommand("rw");
                return true;
            default:
                return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (Intent.ACTION_MEDIA_BUTTON.equals(action)) {
                // v25: botão do fone entregue pelo receptor da sessão.
                KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null) handleMediaKey(event);
                return START_NOT_STICKY;
            } else if (ACTION_PLAY.equals(action)) {
                MainActivity.dispatchCommand("play");
                if (currentSession) updateSessionAndNotification(); // v34: mantem foreground/notificacao viva
                return START_NOT_STICKY;
            } else if (ACTION_PAUSE.equals(action)) {
                MainActivity.dispatchCommand("pause");
                if (currentSession) updateSessionAndNotification(); // v34
                return START_NOT_STICKY;
            } else if (ACTION_NEXT.equals(action)) {
                MainActivity.dispatchCommand("next");
                if (currentSession) updateSessionAndNotification(); // v34
                return START_NOT_STICKY;
            } else if (ACTION_PREV.equals(action)) {
                MainActivity.dispatchCommand("prev");
                if (currentSession) updateSessionAndNotification(); // v34
                return START_NOT_STICKY;
            } else if (ACTION_STOP.equals(action)) {
                // Parar explícito: avisa o app e encerra a sessão/notificação.
                MainActivity.dispatchCommand("stop");
                currentSession = false;
                currentPlaying = false;
                stopSelf();
                return START_NOT_STICKY;
            }
            // ACTION_UPDATE (ou sem ação): atualiza os dados e a notificação.
            if (intent.hasExtra(EXTRA_TITLE)) {
                currentTitle = intent.getStringExtra(EXTRA_TITLE);
            }
            if (intent.hasExtra(EXTRA_ARTIST)) {
                currentArtist = intent.getStringExtra(EXTRA_ARTIST);
            }
            if (intent.hasExtra(EXTRA_ALBUM)) {
                currentAlbum = intent.getStringExtra(EXTRA_ALBUM);
            }
            if (intent.hasExtra(EXTRA_PLAYING)) {
                currentPlaying = intent.getBooleanExtra(EXTRA_PLAYING, false);
            }
            if (intent.hasExtra(EXTRA_SESSION)) {
                currentSession = intent.getBooleanExtra(EXTRA_SESSION, false);
            }
            if (intent.hasExtra(EXTRA_POSITION)) {
                currentPositionMs = intent.getLongExtra(EXTRA_POSITION, 0);
            }
            if (intent.hasExtra(EXTRA_DURATION)) {
                currentDurationMs = intent.getLongExtra(EXTRA_DURATION, 0);
            }
            if (intent.hasExtra(EXTRA_SHUFFLE)) {
                currentShuffle = intent.getIntExtra(EXTRA_SHUFFLE, 0);
            }
            if (intent.hasExtra(EXTRA_REPEAT)) {
                currentRepeat = intent.getIntExtra(EXTRA_REPEAT, 0);
            }
            if (intent.hasExtra(EXTRA_SPEED)) {
                float sp = intent.getFloatExtra(EXTRA_SPEED, 1.0f);
                if (sp > 0) currentSpeed = sp;
            }
        }
        if (!currentSession) {
            // Sem sessão ativa (nenhuma faixa carregada ou Parar explícito):
            // encerra o serviço e a notificação some.
            stopSelf();
            return START_NOT_STICKY;
        }
        reanchor(); // v31: nova ancora a cada estado completo do JS
        lastJsReportMs = SystemClock.elapsedRealtime(); // v36
        if (currentPositionMs != lastJsPosMs) {
            lastJsPosMs = currentPositionMs;
            lastJsPosAdvanceMs = lastJsReportMs; // v38
        }
        updateSessionAndNotification();
        return START_NOT_STICKY;
    }

    /** Chamado pelo MainActivity quando o JS envia a capa da faixa (data URL JPEG). */
    public static void setArtFromDataUrl(String dataUrl) {
        try {
            if (dataUrl == null || dataUrl.isEmpty() || !dataUrl.contains(",")) {
                currentArt = null;
                refreshArt();
                return;
            }
            byte[] bytes = Base64.decode(
                    dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
            if (bytes.length > 1024 * 1024) { currentArt = null; refreshArt(); return; }
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp != null && (bmp.getWidth() > 512 || bmp.getHeight() > 512)) {
                // Reduz p/ no max. 512px: a tela de bloqueio / SystemUI nao
                // precisa de mais que isso e o bitmap fica leve.
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, 512, 512, true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            currentArt = bmp;
        } catch (Exception ignored) {
            currentArt = null;
        }
        // v7: a arte chegou DEPOIS da notificacao ter sido montada — remonta
        // a notificacao e os metadados da MediaSession AGORA, com a arte.
        refreshArt();
    }

    /** Remonta notificacao + MediaSession quando a arte chega (ou some). */
    private static void refreshArt() {
        try {
            PlaybackService svc = instanceRef != null ? instanceRef.get() : null;
            if (svc != null && currentSession) {
                svc.mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        PlaybackService s2 = instanceRef != null ? instanceRef.get() : null;
                        if (s2 != null) s2.updateSessionAndNotification();
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    /** PlaybackState com posição, velocidade real e relógio frescos. */
    private PlaybackState buildPlaybackState() {
        PlaybackState.Builder sb = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_STOP
                        | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_FAST_FORWARD
                        | PlaybackState.ACTION_REWIND)
                .addCustomAction("shuffle",
                        currentShuffle == 1 ? "Aleatório: ligado" : "Aleatório",
                        android.R.drawable.ic_menu_sort_by_size)
                .addCustomAction("repeat",
                        currentRepeat == 0 ? "Repetir: desligado"
                                : (currentRepeat == 1 ? "Repetir: tudo" : "Repetir: esta faixa"),
                        android.R.drawable.ic_menu_rotate)
                // v25: velocidade real da reprodução (0 pausado) + relógio
                // da atualização — sem isso o fone/sistema extrapola a
                // posição errada (andando pausado ou na velocidade errada).
                .setState(currentPlaying
                        ? PlaybackState.STATE_PLAYING
                        : PlaybackState.STATE_PAUSED,
                        Math.max(0, currentPositionMs),
                        currentPlaying ? currentSpeed : 0f,
                        SystemClock.elapsedRealtime());
        if (currentDurationMs > 0) {
            sb.setBufferedPosition(currentDurationMs);
        }
        return sb.build();
    }

    /**
     * v29: atualização leve só da posição (JS envia a cada ~1s enquanto
     * toca). Sem isso, na virada do loop nativo (repetir esta faixa)
     * nenhum evento chegava aqui e o Android extrapolava a posição
     * antiga — a linhazinha da notificação ficava presa no fim da
     * faixa enquanto a música já tocava do início. Só mexe no
     * PlaybackState: não remonta notificação nem metadados, e não
     * inicia o serviço se ele não estiver rodando.
     */
    public static void updatePosition(final long positionMs,
                                      final boolean playing,
                                      final float speed) {
        try {
            final PlaybackService svc = instanceRef != null ? instanceRef.get() : null;
            if (svc == null || !currentSession) return;
            svc.mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!currentSession || svc.mediaSession == null) return;
                    long extrapolated = extrapolatedPositionMs();
                    currentPositionMs = Math.max(0, positionMs);
                    currentPlaying = playing;
                    lastJsReportMs = SystemClock.elapsedRealtime(); // v36
                    if (positionMs != lastJsPosMs) {
                        lastJsPosMs = positionMs;
                        lastJsPosAdvanceMs = lastJsReportMs; // v38
                    }
                    if (speed > 0) currentSpeed = speed;
                    reanchor();
                    // v31: salto p/ tras = virada do loop/recomeco/busca:
                    // refresh completo p/ a SystemUI redesenhar a barra.
                    if (extrapolated - currentPositionMs > 1500) {
                        svc.updateSessionAndNotification();
                    } else {
                        svc.mediaSession.setPlaybackState(svc.buildPlaybackState());
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void updateSessionAndNotification() {
        String title = currentTitle == null || currentTitle.isEmpty()
                ? "Universo Sonoro" : currentTitle;
        String artist = currentArtist == null ? "" : currentArtist;
        String album = currentAlbum == null ? "" : currentAlbum;

        if (mediaSession != null) {
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM,
                            album.isEmpty() ? "Universo Sonoro" : album)
                    // v25: campos de exibição — telas de fone/carros Bluetooth
                    // leem DISPLAY_* quando não leem TITLE/ARTIST/ALBUM.
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
                            album.isEmpty() ? "Universo Sonoro" : album);
            if (currentDurationMs > 0) {
                mb.putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs);
            }
            if (currentArt != null) {
                // v7: ALBUM_ART sozinho nao bastava p/ os controles do
                // sistema (notificacao/tela de bloqueio) no Android 13+,
                // que leem DISPLAY_ICON; ART cobre leitores antigos.
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArt);
                mb.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, currentArt);
                mb.putBitmap(MediaMetadata.METADATA_KEY_ART, currentArt);
            }
            mediaSession.setMetadata(mb.build());
            mediaSession.setPlaybackState(buildPlaybackState());
        }

        Intent openApp = new Intent(this, MainActivity.class);
        openApp.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, openApp, pendingFlags());

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle(title)
                .setContentText(artist.isEmpty() ? "Universo Sonoro" : artist)
                // v20: ícone próprio do app (fone branco) em vez do ícone
                // genérico do sistema — a notificação fica com a cara do app.
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, "Anterior",
                        actionIntent(ACTION_PREV, 1)).build())
                .addAction(new Notification.Action.Builder(
                        currentPlaying
                                ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        currentPlaying ? "Pausar" : "Tocar",
                        actionIntent(currentPlaying ? ACTION_PAUSE : ACTION_PLAY, 2)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "Próxima",
                        actionIntent(ACTION_NEXT, 3)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "Parar",
                        actionIntent(ACTION_STOP, 4)).build());
        if (currentArt != null) {
            b.setLargeIcon(currentArt);
        }
        if (Build.VERSION.SDK_INT >= 21 && mediaSession != null) {
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }
        Notification notif = b.build();
        startForeground(NOTIF_ID, notif);
    }

    private PendingIntent actionIntent(String action, int requestCode) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(this, requestCode, i, pendingFlags());
    }

    private int pendingFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return flags;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Reprodução — Universo Sonoro",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Mostra a música atual e os controles de reprodução.");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // App fechado (removido dos recentes): encerra a sessão/notificação.
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        instanceRef = null;
        mainHandler.removeCallbacks(mediaPressFlush);
        mainHandler.removeCallbacks(positionTicker); // v31
        if (noisyReceiver != null) {
            try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
            noisyReceiver = null;
        }
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Exception ignored) {
            }
            mediaSession = null;
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
