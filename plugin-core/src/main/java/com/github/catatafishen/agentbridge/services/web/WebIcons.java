package com.github.catatafishen.agentbridge.services.web;

import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The AgentBridge mark as the web UI's favicon, its install icons, and the monochrome badge
 * Android shows in the status bar for a notification. All are drawn from the same geometry,
 * once, when the class loads.
 */
public final class WebIcons {

    private static final String CACHE_PUBLIC = "public, max-age=86400";
    private static final String PNG = "image/png";
    private static final int BACKGROUND = 0x1E1F22;
    private static final int FOREGROUND = 0xECEEF2;

    private static final byte[] ICON_SVG = buildIconSvg().getBytes(StandardCharsets.UTF_8);
    private static final byte[] ICON_192_PNG = generateIconPng(192);
    private static final byte[] ICON_512_PNG = generateIconPng(512);
    private static final byte[] BADGE_96_PNG = generateBadgePng(96);

    private WebIcons() {
    }

    public static void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route("/icon.svg", exchange -> serve(exchange, ICON_SVG, "image/svg+xml"));
        registrar.route("/icon-192.png", exchange -> serve(exchange, ICON_192_PNG, PNG));
        registrar.route("/icon-512.png", exchange -> serve(exchange, ICON_512_PNG, PNG));
        registrar.route("/badge-96.png", exchange -> serve(exchange, BADGE_96_PNG, PNG));
    }

    private static void serve(HttpExchange exchange, byte[] bytes, String contentType) throws IOException {
        try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", CACHE_PUBLIC);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    /**
     * Web-optimised mark: dark rounded square, near-white strokes.
     */
    static String buildIconSvg() {
        String stroke = "fill=\"none\" stroke=\"#ECEEF2\" stroke-width=\"0.709\"";
        String arm = stroke + " stroke-linecap=\"round\" stroke-linejoin=\"round\"/>";
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"256\" height=\"256\" viewBox=\"0 0 13 13\">"
            + "<rect width=\"13\" height=\"13\" rx=\"2.6\" fill=\"#1E1F22\"/>"
            + "<path d=\"M 7.925 0 L 3.907 6.5 H 6.98 L 3.907 13 L 9.58 5.318 H 6.389 Z\" fill=\"#ECEEF2\"/>"
            + "<circle cx=\"1.536\" cy=\"1.536\" r=\"1.182\" " + stroke + "/>"
            + "<circle cx=\"11.464\" cy=\"1.536\" r=\"1.182\" " + stroke + "/>"
            + "<circle cx=\"1.536\" cy=\"11.464\" r=\"1.182\" " + stroke + "/>"
            + "<circle cx=\"11.464\" cy=\"11.464\" r=\"1.182\" " + stroke + "/>"
            + "<polyline points=\"1.536,2.718 1.536,5.082 2.955,6.5\" " + arm
            + "<polyline points=\"11.464,2.718 11.464,5.082 10.045,6.5\" " + arm
            + "<polyline points=\"1.536,10.282 1.536,7.918 2.955,6.5\" " + arm
            + "<polyline points=\"11.464,10.282 11.464,7.918 10.045,6.5\" " + arm
            + "</svg>";
    }

    static byte[] generateIconPng(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            applyRenderingHints(g);
            int arc = size / 5;
            g.setColor(new Color(BACKGROUND));
            g.fillRoundRect(0, 0, size, size, arc, arc);
            scale(g, size);
            g.setColor(new Color(FOREGROUND));
            drawMark(g);
        } finally {
            g.dispose();
        }
        return writePng(img);
    }

    /**
     * White silhouette on transparency: Android draws the badge's alpha channel only.
     */
    static byte[] generateBadgePng(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            applyRenderingHints(g);
            scale(g, size);
            g.setColor(Color.WHITE);
            drawMark(g);
        } finally {
            g.dispose();
        }
        return writePng(img);
    }

    private static void applyRenderingHints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
    }

    private static void scale(Graphics2D g, int size) {
        double pad = size * 0.10;
        double scale = (size - 2 * pad) / 13.0;
        g.translate(pad, pad);
        g.scale(scale, scale);
    }

    private static void drawMark(Graphics2D g) {
        Path2D.Double bolt = new Path2D.Double();
        bolt.moveTo(7.925, 0);
        bolt.lineTo(3.907, 6.5);
        bolt.lineTo(6.98, 6.5);
        bolt.lineTo(3.907, 13);
        bolt.lineTo(9.58, 5.318);
        bolt.lineTo(6.389, 5.318);
        bolt.closePath();
        g.fill(bolt);

        g.setStroke(new BasicStroke(0.709f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        double near = 1.536;
        double far = 11.464;
        double r = 1.182;
        double[][] corners = {{near, near}, {far, near}, {near, far}, {far, far}};
        for (double[] c : corners) {
            g.draw(new Ellipse2D.Double(c[0] - r, c[1] - r, r * 2, r * 2));
        }

        // Each arm leaves its corner circle's edge, runs toward the middle, and bends to the bolt.
        Path2D.Double arms = new Path2D.Double();
        arms.moveTo(near, near + r);
        arms.lineTo(near, 5.082);
        arms.lineTo(2.955, 6.5);
        arms.moveTo(far, near + r);
        arms.lineTo(far, 5.082);
        arms.lineTo(10.045, 6.5);
        arms.moveTo(near, far - r);
        arms.lineTo(near, 7.918);
        arms.lineTo(2.955, 6.5);
        arms.moveTo(far, far - r);
        arms.lineTo(far, 7.918);
        arms.lineTo(10.045, 6.5);
        g.draw(arms);
    }

    private static byte[] writePng(BufferedImage img) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "PNG", baos);
        } catch (IOException e) {
            // ImageIO.write to a ByteArrayOutputStream does not do I/O that can fail.
            throw new IllegalStateException("Could not encode an icon as PNG", e);
        }
        return baos.toByteArray();
    }
}
