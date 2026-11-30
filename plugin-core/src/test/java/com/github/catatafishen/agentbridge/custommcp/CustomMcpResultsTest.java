package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.psi.ToolImage;
import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomMcpResultsTest {

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    @Test
    void textAndImagesAreBothKept() {
        ToolResult result = CustomMcpResults.fromResponse(json("""
            {"result":{"content":[
              {"type":"text","text":"Took a screenshot"},
              {"type":"image","data":"QUJD","mimeType":"image/png"}]}}"""));

        assertFalse(result.isError());
        assertEquals("Took a screenshot", result.content());
        assertEquals(List.of(new ToolImage("QUJD", "image/png")), result.images());
    }

    @Test
    void aToolLevelErrorIsFlaggedAndPrefixed() {
        ToolResult result = CustomMcpResults.fromResponse(json("""
            {"result":{"isError":true,"content":[{"type":"text","text":"page closed"}]}}"""));

        assertTrue(result.isError());
        assertEquals("Error: page closed", result.content());
    }

    @Test
    void aProtocolErrorBecomesAnErrorResult() {
        ToolResult result = CustomMcpResults.fromResponse(json("""
            {"error":{"code":-32602,"message":"unknown tool"}}"""));

        assertTrue(result.isError());
        assertEquals("Error from MCP server: unknown tool", result.content());
    }

    @Test
    void aResponseWithoutResultIsAnEmptySuccess() {
        ToolResult result = CustomMcpResults.fromResponse(new JsonObject());

        assertFalse(result.isError());
        assertEquals("", result.content());
        assertTrue(result.images().isEmpty());
    }

    @Test
    void imagesWithoutDataOrWithANonImageTypeAreSkipped() {
        List<ToolImage> images = CustomMcpResults.extractImages(json("""
            {"content":[
              {"type":"image","mimeType":"image/png"},
              {"type":"image","data":"QUJD","mimeType":"application/pdf"},
              {"type":"image","data":"QUJD"},
              {"type":"resource","data":"QUJD","mimeType":"image/png"}]}"""));

        assertTrue(images.isEmpty());
    }
}
