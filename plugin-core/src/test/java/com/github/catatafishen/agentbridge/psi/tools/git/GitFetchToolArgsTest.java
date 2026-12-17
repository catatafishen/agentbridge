package com.github.catatafishen.agentbridge.psi.tools.git;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GitFetchToolArgsTest {

    private static JsonObject args(String... keyValues) {
        JsonObject args = new JsonObject();
        for (int i = 0; i < keyValues.length; i += 2) {
            args.addProperty(keyValues[i], keyValues[i + 1]);
        }
        return args;
    }

    @Test
    void branchWithoutRemoteFetchesFromOrigin() {
        assertEquals(List.of("fetch", "origin", "pull/1342/head:pr/1342"),
            GitFetchTool.buildFetchArgs(args("branch", "pull/1342/head:pr/1342")));
    }

    @Test
    void branchWithEmptyRemoteFetchesFromOrigin() {
        assertEquals(List.of("fetch", "origin", "main"),
            GitFetchTool.buildFetchArgs(args("remote", "", "branch", "main")));
    }

    @Test
    void explicitRemoteAndBranchAreKept() {
        assertEquals(List.of("fetch", "upstream", "main"),
            GitFetchTool.buildFetchArgs(args("remote", "upstream", "branch", "main")));
    }

    @Test
    void remoteOnlyIsKept() {
        assertEquals(List.of("fetch", "upstream"), GitFetchTool.buildFetchArgs(args("remote", "upstream")));
    }

    @Test
    void neitherLeavesTheRemoteToGit() {
        assertEquals(List.of("fetch"), GitFetchTool.buildFetchArgs(new JsonObject()));
    }

    @Test
    void flagsComeBeforeRemoteAndBranch() {
        JsonObject a = args("branch", "main");
        a.addProperty("prune", true);
        a.addProperty("tags", true);
        assertEquals(List.of("fetch", "--prune", "--tags", "origin", "main"), GitFetchTool.buildFetchArgs(a));
    }
}
