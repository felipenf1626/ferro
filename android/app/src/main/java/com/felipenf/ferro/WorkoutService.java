package com.felipenf.ferro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Serviço em primeiro plano do treino. Recebe do app a linha do tempo das
 * próximas fases (horários absolutos) e, na hora de cada uma, fala o aviso
 * (ou toca o bipe) e atualiza a notificação com a contagem regressiva.
 * Como é um serviço em primeiro plano com wake lock, funciona com a tela bloqueada.
 *
 * Música: antes de cada aviso pede o "foco de áudio" ao Android.
 *  - modo "pause": foco transitório → YouTube/Spotify pausam e voltam sozinhos depois.
 *  - modo "duck":  foco transitório com abaixamento → a música só abaixa o volume.
 */
public class WorkoutService extends Service implements TextToSpeech.OnInitListener {

    public static final String ACTION_SCHEDULE = "com.felipenf.ferro.SCHEDULE";
    public static final String ACTION_SPEAK = "com.felipenf.ferro.SPEAK";
    public static final String ACTION_PAUSE = "com.felipenf.ferro.PAUSE";
    public static final String EXTRA_JSON = "json";

    private static final String CHANNEL_ID = "treino";
    private static final int NOTIF_ID = 1;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object scheduleToken = new Object();

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsOk = false;
    private String pendingSpeech = null;
    private String pendingKind = null;
    private int utteranceSeq = 0;
    private String lastUtteranceId = null;

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private int focusGain = 0;
    private final Runnable abandonFocusTask = this::abandonFocus;

    private ToneGenerator tone;
    private PowerManager.WakeLock wakeLock;

    // Estado mostrado na notificação
    private String title = "Ferro";
    private String label = "Treino em andamento";
    private long phaseEndAt = 0;
    private boolean paused = false;

    // Preferências vindas do app
    private boolean voice = true;
    private String audioMode = "pause";

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        createChannel();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ferro:treino");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(4L * 60 * 60 * 1000); // no máximo 4 h
        tts = new TextToSpeech(this, this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        goForeground();
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        try {
            String json = intent.getStringExtra(EXTRA_JSON);
            JSONObject msg = json != null ? new JSONObject(json) : new JSONObject();
            readPrefs(msg);
            switch (intent.getAction()) {
                case ACTION_SCHEDULE:
                    applySchedule(msg);
                    break;
                case ACTION_SPEAK:
                    paused = false;
                    label = msg.optString("label", label);
                    phaseEndAt = msg.optLong("endAt", 0);
                    updateNotification();
                    announce(msg.optString("speech", ""), msg.optString("kind", ""));
                    break;
                case ACTION_PAUSE:
                    handler.removeCallbacksAndMessages(scheduleToken);
                    paused = true;
                    JSONObject cur = msg.optJSONObject("current");
                    if (cur != null) label = cur.optString("label", label);
                    updateNotification();
                    break;
            }
        } catch (Exception ignored) {
        }
        return START_NOT_STICKY;
    }

    private void readPrefs(JSONObject msg) {
        voice = msg.optBoolean("voice", voice);
        audioMode = "duck".equals(msg.optString("audioMode", audioMode)) ? "duck" : "pause";
        String t = msg.optString("title", "");
        if (!t.isEmpty()) title = t;
    }

    /** Substitui a programação: cada evento dispara na hora marcada (relógio de parede). */
    private void applySchedule(JSONObject msg) throws Exception {
        handler.removeCallbacksAndMessages(scheduleToken);
        paused = false;
        JSONObject cur = msg.optJSONObject("current");
        if (cur != null) {
            label = cur.optString("label", label);
            phaseEndAt = cur.optLong("endAt", 0);
        }
        updateNotification();

        JSONArray events = msg.optJSONArray("events");
        if (events == null) return;
        long nowWall = System.currentTimeMillis();
        long nowUp = SystemClock.uptimeMillis();
        for (int i = 0; i < events.length(); i++) {
            final JSONObject ev = events.getJSONObject(i);
            long at = ev.optLong("at", 0);
            long delay = at - nowWall;
            if (delay < -2000) continue; // já passou
            handler.postAtTime(() -> fire(ev), scheduleToken, nowUp + Math.max(0, delay));
        }
    }

    private void fire(JSONObject ev) {
        String kind = ev.optString("kind", "");
        label = ev.optString("label", label);
        phaseEndAt = ev.optLong("endAt", 0);
        updateNotification();
        announce(ev.optString("speech", ""), kind);
        if ("end".equals(kind)) {
            // Treino concluído: encerra o serviço depois do aviso.
            handler.postDelayed(this::stopSelf, 10000);
        }
    }

    // ------------------------------------------------------------ Avisos

    private void announce(String speech, String kind) {
        if (voice && speech != null && !speech.isEmpty()) {
            if (!ttsReady) {
                pendingSpeech = speech;
                pendingKind = kind;
                return;
            }
            if (ttsOk) {
                speak(speech);
                return;
            }
        }
        beep(kind);
    }

    private void speak(final String text) {
        requestFocus();
        final String id = "u" + (++utteranceSeq);
        lastUtteranceId = id;
        handler.removeCallbacks(abandonFocusTask);
        // Pequena espera para a música pausar/abaixar antes da voz começar.
        handler.postDelayed(() -> {
            if (tts != null && id.equals(lastUtteranceId)) {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id);
            }
        }, "pause".equals(audioMode) ? 500 : 300);
    }

    private void beep(final String kind) {
        final int toneType;
        final int duration;
        switch (kind) {
            case "series":
            case "incline":
                toneType = ToneGenerator.TONE_PROP_BEEP2;
                duration = 400;
                break;
            case "rest":
                toneType = ToneGenerator.TONE_DTMF_0;
                duration = 400;
                break;
            case "end":
                toneType = ToneGenerator.TONE_PROP_ACK;
                duration = 400;
                break;
            default:
                return; // preparação: sem bipe
        }
        requestFocus();
        lastUtteranceId = null;
        handler.removeCallbacks(abandonFocusTask);
        handler.postDelayed(() -> {
            try {
                if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
                tone.startTone(toneType, duration);
            } catch (Exception ignored) {
            }
            handler.postDelayed(abandonFocusTask, duration + 600);
        }, "pause".equals(audioMode) ? 500 : 250);
    }

    @Override
    public void onInit(int status) {
        ttsReady = true;
        if (status == TextToSpeech.SUCCESS && tts != null) {
            int r = tts.setLanguage(Locale.forLanguageTag("pt-BR"));
            ttsOk = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
            tts.setAudioAttributes(speechAttributes());
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                }

                @Override
                public void onDone(String utteranceId) {
                    finished(utteranceId);
                }

                @Override
                @Deprecated
                public void onError(String utteranceId) {
                    finished(utteranceId);
                }

                @Override
                public void onError(String utteranceId, int errorCode) {
                    finished(utteranceId);
                }
            });
        }
        if (pendingSpeech != null) {
            String s = pendingSpeech, k = pendingKind;
            pendingSpeech = null;
            pendingKind = null;
            final String fs = s, fk = k;
            handler.post(() -> announce(fs, fk));
        }
    }

    /** Fim da fala: devolve o áudio para a música (só se não houver outra fala na fila). */
    private void finished(final String utteranceId) {
        handler.post(() -> {
            if (utteranceId != null && utteranceId.equals(lastUtteranceId)) {
                handler.removeCallbacks(abandonFocusTask);
                handler.postDelayed(abandonFocusTask, 350);
            }
        });
    }

    // ------------------------------------------------------------ Foco de áudio

    private AudioAttributes speechAttributes() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
    }

    private void requestFocus() {
        int gain = "duck".equals(audioMode)
                ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT;
        if (focusRequest == null || focusGain != gain) {
            if (focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
            focusRequest = new AudioFocusRequest.Builder(gain)
                    .setAudioAttributes(speechAttributes())
                    .setOnAudioFocusChangeListener(change -> { })
                    .build();
            focusGain = gain;
        }
        audioManager.requestAudioFocus(focusRequest);
    }

    private void abandonFocus() {
        if (focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
    }

    // ------------------------------------------------------------ Notificação

    private void createChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Treino em andamento", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Contagem do treino e fase atual");
        ch.setShowBadge(false);
        ch.setSound(null, null);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_ferro)
                .setColor(0xFFFF5A36)
                .setContentTitle(label)
                .setContentText(paused ? title + " · pausado" : title)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);

        if (!paused && phaseEndAt > System.currentTimeMillis()) {
            b.setShowWhen(true)
                    .setWhen(phaseEndAt)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(true);
        } else {
            b.setShowWhen(false);
        }
        return b.build();
    }

    private void goForeground() {
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            try {
                nm.notify(NOTIF_ID, buildNotification());
            } catch (SecurityException ignored) {
                // sem permissão de notificação: o treino continua mesmo assim
            }
        }
    }

    // ------------------------------------------------------------ Ciclo de vida

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        abandonFocus();
        if (tone != null) {
            tone.release();
            tone = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
