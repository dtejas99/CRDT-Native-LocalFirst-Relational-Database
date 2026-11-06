package com.anvil.backend.benchmark;

import java.util.List;
import java.util.Locale;

/** Draws a simple multi-series line chart as an SVG string (no external libraries). */
public final class SvgChart {
    private SvgChart() {
    }

    public record Series(String name, List<double[]> points) {
    }

    private static final String[] COLORS = {"#2563eb", "#dc2626", "#059669", "#d97706"};

    public static String line(String title, String xLabel, String yLabel, List<Series> series) {
        int w = 640;
        int h = 380;
        int left = 70;
        int right = 20;
        int top = 40;
        int bottom = 60;
        double minX = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double maxY = 0;
        for (Series s : series) {
            for (double[] p : s.points()) {
                minX = Math.min(minX, p[0]);
                maxX = Math.max(maxX, p[0]);
                maxY = Math.max(maxY, p[1]);
            }
        }
        if (minX == Double.MAX_VALUE) {
            minX = 0;
            maxX = 1;
        }
        if (maxX == minX) maxX = minX + 1;
        if (maxY <= 0) maxY = 1;
        maxY *= 1.1;
        double pw = w - left - right;
        double ph = h - top - bottom;

        StringBuilder sb = new StringBuilder();
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(w).append(' ').append(h)
                .append("\" font-family=\"sans-serif\" font-size=\"12\">");
        sb.append("<rect width=\"").append(w).append("\" height=\"").append(h).append("\" fill=\"white\"/>");
        sb.append("<text x=\"").append(w / 2).append("\" y=\"22\" text-anchor=\"middle\" font-size=\"15\" font-weight=\"bold\">")
                .append(esc(title)).append("</text>");
        for (int i = 0; i <= 5; i++) {
            double yv = maxY * i / 5;
            double y = top + ph - ph * i / 5;
            sb.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"#e5e7eb\"/>", left, y, w - right, y));
            sb.append(String.format(Locale.ROOT, "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\">%s</text>", left - 6, y + 4, num(yv)));
            double xv = minX + (maxX - minX) * i / 5;
            double x = left + pw * i / 5;
            sb.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s</text>", x, top + (int) ph + 16, num(xv)));
        }
        sb.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"#111\"/>", left, top, left, top + (int) ph));
        sb.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"#111\"/>", left, top + (int) ph, w - right, top + (int) ph));
        sb.append("<text x=\"").append(left + (int) (pw / 2)).append("\" y=\"").append(h - 28)
                .append("\" text-anchor=\"middle\">").append(esc(xLabel)).append("</text>");
        sb.append("<text transform=\"translate(16,").append(top + (int) (ph / 2)).append(") rotate(-90)\" text-anchor=\"middle\">")
                .append(esc(yLabel)).append("</text>");
        int idx = 0;
        for (Series s : series) {
            String color = COLORS[idx % COLORS.length];
            StringBuilder pts = new StringBuilder();
            for (double[] p : s.points()) {
                double x = left + pw * (p[0] - minX) / (maxX - minX);
                double y = top + ph - ph * p[1] / maxY;
                pts.append(String.format(Locale.ROOT, "%.1f,%.1f ", x, y));
            }
            sb.append("<polyline fill=\"none\" stroke=\"").append(color).append("\" stroke-width=\"2\" points=\"").append(pts.toString().trim()).append("\"/>");
            for (double[] p : s.points()) {
                double x = left + pw * (p[0] - minX) / (maxX - minX);
                double y = top + ph - ph * p[1] / maxY;
                sb.append(String.format(Locale.ROOT, "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"3.5\" fill=\"%s\"/>", x, y, color));
            }
            int lx = left + 10 + idx * 170;
            sb.append("<rect x=\"").append(lx).append("\" y=\"").append(h - 14).append("\" width=\"12\" height=\"4\" fill=\"").append(color).append("\"/>");
            sb.append("<text x=\"").append(lx + 17).append("\" y=\"").append(h - 8).append("\">").append(esc(s.name())).append("</text>");
            idx++;
        }
        return sb.append("</svg>").toString();
    }

    private static String num(double v) {
        if (Math.abs(v) >= 100) return String.format(Locale.ROOT, "%.0f", v);
        if (Math.abs(v) >= 10) return String.format(Locale.ROOT, "%.1f", v);
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
