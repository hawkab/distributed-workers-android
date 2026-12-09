package local.hwak.fleetworker;

import android.content.ComponentName;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** All callbacks run on the main looper. The admission thread reads only the resulting flag. */
final class TvPlaybackMonitor {
    private final MediaSessionManager sessions;
    private final AudioManager audio;
    private final ComponentName access;
    private final Consumer<Boolean> changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<MediaSession.Token, Session> tracked = new HashMap<>();
    private boolean listening, readable, audioMedia, closed;
    private volatile boolean restricted = true;

    TvPlaybackMonitor(Context c, Consumer<Boolean> changed) {
        this.sessions = c.getSystemService(MediaSessionManager.class);
        this.audio = c.getSystemService(AudioManager.class);
        this.access = new ComponentName(c, TvMediaAccess.class);
        this.changed = changed;
    }

    boolean restricted() { return restricted; }

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionEvents = this::replace;
    private final AudioManager.AudioPlaybackCallback audioEvents = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            updateAudio(configs);
        }
    };
    void start() {
        audio.registerAudioPlaybackCallback(audioEvents, main);
        updateAudio(audio.getActivePlaybackConfigurations());
        refreshSessions();
    }
    private void updateAudio(List<AudioPlaybackConfiguration> configs) {
        if (closed) return;
        audioMedia = false;
        for (AudioPlaybackConfiguration cfg : configs) {
            if (cfg.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA) {
                audioMedia = true;
                break;
            }
        }
        publish();
    }
    void refreshSessions() {
        if (closed) return;
        try {
            if (!listening) {
                sessions.addOnActiveSessionsChangedListener(sessionEvents, access, main);
                listening = true;
            }
            replace(sessions.getActiveSessions(access));
        } catch (SecurityException unavailable) {
            if (listening) sessions.removeOnActiveSessionsChangedListener(sessionEvents);
            listening = false;
            replace(null);
        }
    }
    private void replace(List<MediaController> current) {
        if (closed) return;
        readable = current != null && listening;
        Set<MediaSession.Token> keep = new HashSet<>();
        if (readable) for (MediaController controller : current) {
            MediaSession.Token token = controller.getSessionToken();
            keep.add(token);
            if (!tracked.containsKey(token)) {
                Session session = new Session(controller);
                tracked.put(token, session);
                controller.registerCallback(session, main);
                session.active = active(controller.getPlaybackState());
            }
        }
        tracked.entrySet().removeIf(entry -> {
            if (keep.contains(entry.getKey())) return false;
            entry.getValue().detach();
            return true;
        });
        publish();
    }
    private final class Session extends MediaController.Callback {
        final MediaController controller;
        boolean active;
        Session(MediaController controller) { this.controller = controller; }
        void detach() { controller.unregisterCallback(this); }
        @Override public void onPlaybackStateChanged(PlaybackState state) {
            active = active(state);
            publish();
        }
        @Override public void onSessionDestroyed() {
            if (tracked.remove(controller.getSessionToken(), this)) detach();
            publish();
        }
    }
    private static boolean active(PlaybackState state) {
        return state != null && activeState(state.getState());
    }
    static boolean activeState(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING:
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return true;
            default:
                return false;
        }
    }
    private void publish() {
        if (closed) return;
        boolean next = !readable || audioMedia;
        if (!next) for (Session session : tracked.values()) {
            if (session.active) { next = true; break; }
        }
        if (next != restricted) {
            restricted = next;
            changed.accept(next);
        }
    }
    void close() {
        closed = true;
        if (listening) sessions.removeOnActiveSessionsChangedListener(sessionEvents);
        audio.unregisterAudioPlaybackCallback(audioEvents);
        for (Session session : tracked.values()) session.detach();
        tracked.clear();
    }
}
