package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.model.PlanUsage;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.util.messages.Topic;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The last plan usage each agent reported. A plan belongs to the account, not to a project, so every project's chat
 * shows the same figures; that is why this is an application service.
 *
 * <p>Usage is kept by agent profile id, so the chat shows the figures of the profile it is connected to; two
 * profiles of one agent may be signed in to different accounts.</p>
 */
@Service(Service.Level.APP)
public final class PlanUsageService {

    /** Told on the publishing thread whenever an agent reports new plan usage. */
    public static final Topic<Listener> TOPIC = Topic.create("AgentBridge.PlanUsage", Listener.class);

    private final Map<String, PlanUsage> latestByProfile = new ConcurrentHashMap<>();

    public static @NotNull PlanUsageService getInstance() {
        return ApplicationManager.getApplication().getService(PlanUsageService.class);
    }

    /** Keeps {@code usage} as the plan usage of {@code profileId} and tells the listeners. */
    public void report(@NotNull String profileId, @NotNull PlanUsage usage) {
        latestByProfile.put(profileId, usage);
        ApplicationManager.getApplication().getMessageBus().syncPublisher(TOPIC).planUsageChanged(profileId, usage);
    }

    /** The last plan usage {@code profileId} reported, or null when it reported none since the IDE started. */
    public @Nullable PlanUsage latest(@NotNull String profileId) {
        return latestByProfile.get(profileId);
    }

    public interface Listener {
        void planUsageChanged(@NotNull String profileId, @NotNull PlanUsage usage);
    }
}
