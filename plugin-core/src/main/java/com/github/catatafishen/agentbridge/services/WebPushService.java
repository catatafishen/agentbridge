package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.services.web.WebNotifier;
import com.github.catatafishen.agentbridge.services.web.WebPushRoutes;
import com.github.catatafishen.agentbridge.settings.ChatWebServerSettings;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The project's Web Push subscriptions and the sender that reaches them, over
 * {@link WebPushSender}.
 *
 * <p>The VAPID key pair is created the first time a device asks for it and kept in the web
 * server's settings, so subscriptions stay valid across IDE restarts. Subscriptions are kept in
 * {@code .idea/push-subscriptions.json}.</p>
 */
final class WebPushService implements WebPushRoutes.Subscriptions, WebNotifier.Sender {

    private static final Logger LOG = Logger.getInstance(WebPushService.class);

    private final Project project;
    private final AtomicReference<WebPushSender> sender = new AtomicReference<>();
    /**
     * Held while creating {@link #sender}, so the keys are generated and saved only once.
     */
    private final Object createLock = new Object();

    WebPushService(@NotNull Project project) {
        this.project = project;
    }

    @Override
    public @Nullable String publicKey() {
        WebPushSender wp = getOrCreate();
        return wp == null ? null : wp.getVapidPublicKeyBase64();
    }

    @Override
    public void add(@NotNull String endpoint, @NotNull String p256dh, @NotNull String auth) {
        WebPushSender wp = getOrCreate();
        if (wp == null) {
            LOG.warn("[WebPush] Subscription dropped: no push keys");
            return;
        }
        wp.addSubscription(new WebPushSender.PushSubscription(endpoint, p256dh, auth));
    }

    @Override
    public void remove(@NotNull String endpoint) {
        WebPushSender wp = getOrCreate();
        if (wp != null) wp.removeSubscription(endpoint);
    }

    @Override
    public boolean hasSubscribers() {
        WebPushSender wp = getOrCreate();
        return wp != null && wp.hasSubscriptions();
    }

    @Override
    public void send(@NotNull String payload) {
        WebPushSender wp = getOrCreate();
        if (wp != null) wp.sendToAll(payload);
    }

    /**
     * Returns the sender, creating it with the saved keys (or new ones) on first use; {@code null}
     * if that fails, which is logged.
     */
    private @Nullable WebPushSender getOrCreate() {
        WebPushSender existing = sender.get();
        if (existing != null) return existing;
        synchronized (createLock) {
            existing = sender.get();
            if (existing != null) return existing;
            try {
                WebPushSender created = new WebPushSender(keyPair(), subscriptionsFile());
                sender.set(created);
                return created;
            } catch (Exception e) {
                LOG.warn("[WebPush] Failed to initialise WebPushSender: " + e.getMessage(), e);
                return null;
            }
        }
    }

    private KeyPair keyPair() throws GeneralSecurityException {
        ChatWebServerSettings settings = ChatWebServerSettings.getInstance(project);
        KeyPair kp = WebPushSender.deserializeKeyPair(settings.getVapidPrivateKey(), settings.getVapidPublicKey());
        if (kp != null) return kp;
        kp = WebPushSender.generateVapidKeyPair();
        String[] serialized = WebPushSender.serializeKeyPair(kp);
        settings.setVapidPrivateKey(serialized[0]);
        settings.setVapidPublicKey(serialized[1]);
        LOG.info("[WebPush] Generated new VAPID key pair");
        return kp;
    }

    /**
     * {@code null} for a project without a directory; subscriptions then last until the IDE closes.
     */
    private @Nullable Path subscriptionsFile() {
        String basePath = project.getBasePath();
        return basePath != null ? Path.of(basePath, ".idea", "push-subscriptions.json") : null;
    }
}
