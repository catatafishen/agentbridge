package com.github.catatafishen.agentbridge.services.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebAppRoutesTest {

    @ParameterizedTest
    @ValueSource(strings = {"/app", "/app/", "/app/chat", "/app/changes/src/Main.java"})
    void shellIsServedForTheAppAndItsClientRoutes(String path) {
        assertTrue(WebAppRoutes.isAppRoute(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/apple", "/application", "/ap"})
    void pathsThatOnlyShareThePrefixAreNotAppRoutes(String path) {
        assertFalse(WebAppRoutes.isAppRoute(path));
    }

    @Test
    void knownAssetResolvesToItsName() {
        assertEquals("app.js", WebAppRoutes.assetName("/assets/app.js"));
        assertEquals("app.css", WebAppRoutes.assetName("/assets/app.css"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/assets/../chat.css", "/assets/app.html", "/assets/sw.js", "/assets/", "/assets/app.js/x", "/other/app.js"})
    void anythingOffTheAllowListIsNotAnAsset(String path) {
        assertNull(WebAppRoutes.assetName(path));
    }

    @Test
    void storedSessionsRoundTrip() {
        List<WebSessionStore.Session> sessions = List.of(
            new WebSessionStore.Session("abc123", "Chrome on Android", 10, 20),
            new WebSessionStore.Session("def456", "Safari on iPhone", 30, 40));
        String json = PasswordSafeSessionPersistence.serialize(sessions);
        assertEquals(sessions, PasswordSafeSessionPersistence.parse(json));
    }

    @Test
    void storedSessionWithoutATokenHashIsSkipped() {
        String json = "[{\"label\":\"broken\"},{\"tokenHash\":\"abc\",\"createdAt\":1,\"lastSeen\":2}]";
        assertEquals(
            List.of(new WebSessionStore.Session("abc", "", 1, 2)),
            PasswordSafeSessionPersistence.parse(json));
    }
}
