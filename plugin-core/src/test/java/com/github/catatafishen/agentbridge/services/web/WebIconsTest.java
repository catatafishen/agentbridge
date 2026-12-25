package com.github.catatafishen.agentbridge.services.web;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebIconsTest {

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G'};

    @Test
    void svgIsAStandalone256PixelSvgWithTheBolt() {
        String svg = WebIcons.buildIconSvg();
        assertTrue(svg.startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"256\" height=\"256\""));
        assertTrue(svg.endsWith("</svg>"));
        assertTrue(svg.contains("<path d=\"M 7.925 0"), "the lightning bolt");
        assertTrue(svg.contains("<rect"), "the dark background");
    }

    @Test
    void iconIsAPng() {
        assertArrayEquals(PNG_SIGNATURE, Arrays.copyOf(WebIcons.generateIconPng(192), 4));
    }

    @Test
    void badgeIsAPng() {
        assertArrayEquals(PNG_SIGNATURE, Arrays.copyOf(WebIcons.generateBadgePng(96), 4));
    }

    @Test
    void largerIconsTakeMoreBytes() {
        assertTrue(WebIcons.generateIconPng(512).length > WebIcons.generateIconPng(64).length);
    }
}
