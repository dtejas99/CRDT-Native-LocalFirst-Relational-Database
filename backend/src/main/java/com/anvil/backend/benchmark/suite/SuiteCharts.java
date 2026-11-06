package com.anvil.backend.benchmark.suite;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SVG line and grouped-bar charts with categorical x axes, optional logarithmic y axes, min-max whiskers,
 * a title, a "test conditions" subtitle, labelled axes (with units) and a legend. No external libraries.
 */
public final class SuiteCharts {
    private SuiteCharts() {
    }

    /** One data series; {@code lo}/{@code hi} (optional) draw min-max whiskers; null values are gaps. */
    public record Series(String name, List<Double> values, List<Double> lo, List<Double> hi) {
        public Series(String name, List<Double> values) {
            this(name, values, null, null);
        }
    }

    private static final String[] COLORS = {"#1f77b4", "#d62728", "#2ca02c", "#ff7f0e", "#9467bd", "#8c564b"};
    private static final int W = 780;
    private static final int H = 470;
    private static final int LEFT = 86;
    private static final int RIGHT = 28;
    private static final int TOP = 78;
    private static final int BOTTOM = 112;

    public static String lines(String title, String subtitle, String xLabel, String yLabel, List<String> categories,
                               List<Series> series, boolean logY) {
        Frame f = new Frame(title, subtitle, xLabel, yLabel, categories, series, logY);
        StringBuilder sb = f.begin();
        int idx = 0;
        for (Series s : series) {
            String color = COLORS[idx % COLORS.length];
            StringBuilder pts = new StringBuilder();
            for (int i = 0; i < categories.size(); i++) {
                Double v = value(s, i);
                if (v == null || (logY && v <= 0)) continue;
                pts.append(String.format(Locale.ROOT, "%.1f,%.1f ", f.x(i), f.y(v)));
            }
            sb.append("<polyline fill=\"none\" stroke=\"").append(color).append("\" stroke-width=\"2.2\" points=\"")
                    .append(pts.toString().trim()).append("\"/>");
            for (int i = 0; i < categories.size(); i++) {
                Double v = value(s, i);
                if (v == null || (logY && v <= 0)) continue;
                whisker(sb, f, s, i, color);
                marker(sb, idx, f.x(i), f.y(v), color);
            }
            idx++;
        }
        return f.end(sb);
    }

    public static String bars(String title, String subtitle, String xLabel, String yLabel, List<String> categories,
                              List<Series> series, boolean logY) {
        Frame f = new Frame(title, subtitle, xLabel, yLabel, categories, series, logY);
        StringBuilder sb = f.begin();
        int groups = categories.size();
        double groupW = f.plotW / groups;
        double barW = Math.min(46, groupW * 0.8 / series.size());
        for (int i = 0; i < groups; i++) {
            double start = f.left + groupW * i + (groupW - barW * series.size()) / 2;
            for (int k = 0; k < series.size(); k++) {
                Double v = value(series.get(k), i);
                if (v == null || (logY && v <= 0)) continue;
                double y = f.y(v);
                double base = f.top + f.plotH;
                String color = COLORS[k % COLORS.length];
                sb.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"%.1f\" height=\"%.1f\" fill=\"%s\"/>",
                        start + barW * k, y, barW - 2, Math.max(0, base - y), color));
                sb.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\" font-size=\"10\" fill=\"#222\">%s</text>",
                        start + barW * k + (barW - 2) / 2, y - 4, si(v)));
            }
        }
        return f.end(sb);
    }

    // ------------------------------------------------------------------ internals

    private static Double value(Series s, int i) {
        return i < s.values().size() ? s.values().get(i) : null;
    }

    private static void whisker(StringBuilder sb, Frame f, Series s, int i, String color) {
        if (s.lo() == null || s.hi() == null || i >= s.lo().size() || s.lo().get(i) == null || s.hi().get(i) == null) return;
        double lo = s.lo().get(i);
        double hi = s.hi().get(i);
        if (f.log && lo <= 0) return;
        double x = f.x(i);
        sb.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"%s\" stroke-width=\"1.2\"/>", x, f.y(lo), x, f.y(hi), color));
        sb.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"%s\" stroke-width=\"1.2\"/>", x - 4, f.y(lo), x + 4, f.y(lo), color));
        sb.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"%s\" stroke-width=\"1.2\"/>", x - 4, f.y(hi), x + 4, f.y(hi), color));
    }

    private static void marker(StringBuilder sb, int idx, double x, double y, String color) {
        switch (idx % 4) {
            case 0 -> sb.append(String.format(Locale.ROOT, "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"4.5\" fill=\"%s\"/>", x, y, color));
            case 1 -> sb.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"9\" height=\"9\" fill=\"%s\"/>", x - 4.5, y - 4.5, color));
            case 2 -> sb.append(String.format(Locale.ROOT, "<polygon points=\"%.1f,%.1f %.1f,%.1f %.1f,%.1f\" fill=\"%s\"/>", x, y - 5.5, x - 5, y + 4, x + 5, y + 4, color));
            default -> sb.append(String.format(Locale.ROOT, "<polygon points=\"%.1f,%.1f %.1f,%.1f %.1f,%.1f %.1f,%.1f\" fill=\"%s\"/>", x, y - 6, x + 6, y, x, y + 6, x - 6, y, color));
        }
    }

    /** Shared plot frame: axes, grid, ticks, titles, legend. */
    private static final class Frame {
        final String title;
        final String subtitle;
        final String xLabel;
        final String yLabel;
        final List<String> cats;
        final List<Series> series;
        final boolean log;
        final double left = LEFT;
        final double top = TOP;
        final double plotW = W - LEFT - RIGHT;
        final double plotH = H - TOP - BOTTOM;
        double yMin;
        double yMax;

        Frame(String title, String subtitle, String xLabel, String yLabel, List<String> cats, List<Series> series, boolean log) {
            this.title = title;
            this.subtitle = subtitle;
            this.xLabel = xLabel;
            this.yLabel = yLabel;
            this.cats = cats;
            this.series = series;
            this.log = log;
            double lo = Double.MAX_VALUE;
            double hi = 0;
            for (Series s : series) {
                for (List<Double> l : java.util.Arrays.asList(s.values(), s.lo(), s.hi())) {
                    if (l == null) continue;
                    for (Double v : l) {
                        if (v == null || (log && v <= 0)) continue;
                        lo = Math.min(lo, v);
                        hi = Math.max(hi, v);
                    }
                }
            }
            if (lo == Double.MAX_VALUE) {
                lo = 1;
                hi = 10;
            }
            if (log) {
                yMin = Math.pow(10, Math.floor(Math.log10(lo)));
                yMax = Math.pow(10, Math.ceil(Math.log10(hi)));
                if (yMax <= yMin) yMax = yMin * 10;
            } else {
                yMin = 0;
                yMax = niceMax(hi);
            }
        }

        double x(int i) {
            return left + plotW * (i + 0.5) / cats.size();
        }

        double y(double v) {
            double frac = log ? (Math.log10(Math.max(v, yMin)) - Math.log10(yMin)) / (Math.log10(yMax) - Math.log10(yMin))
                    : (v - yMin) / (yMax - yMin);
            return top + plotH - plotH * Math.max(0, Math.min(1, frac));
        }

        StringBuilder begin() {
            StringBuilder sb = new StringBuilder();
            sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(W).append(' ').append(H)
                    .append("\" width=\"").append(W).append("\" height=\"").append(H).append("\" font-family=\"Helvetica, Arial, sans-serif\" font-size=\"12\">");
            sb.append("<rect width=\"").append(W).append("\" height=\"").append(H).append("\" fill=\"#ffffff\"/>");
            sb.append("<text x=\"").append(W / 2).append("\" y=\"24\" text-anchor=\"middle\" font-size=\"16\" font-weight=\"bold\" fill=\"#111\">")
                    .append(esc(title)).append("</text>");
            int line = 0;
            for (String part : wrap(subtitle, 120)) {
                sb.append("<text x=\"").append(W / 2).append("\" y=\"").append(42 + 14 * line++)
                        .append("\" text-anchor=\"middle\" font-size=\"10.5\" fill=\"#555\">").append(esc(part)).append("</text>");
            }
            // horizontal grid + y ticks
            if (log) {
                int d0 = (int) Math.round(Math.log10(yMin));
                int d1 = (int) Math.round(Math.log10(yMax));
                for (int d = d0; d <= d1; d++) tick(sb, Math.pow(10, d));
            } else {
                for (int i = 0; i <= 5; i++) tick(sb, yMin + (yMax - yMin) * i / 5.0);
            }
            sb.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"#111\"/>", left, top, left, top + plotH));
            sb.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"#111\"/>", left, top + plotH, left + plotW, top + plotH));
            for (int i = 0; i < cats.size(); i++) {
                sb.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\" fill=\"#111\">%s</text>", x(i), top + plotH + 18, esc(cats.get(i))));
            }
            sb.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\" font-size=\"12.5\" fill=\"#111\">%s</text>", left + plotW / 2, top + plotH + 40, esc(xLabel)));
            sb.append(String.format(Locale.ROOT, "<text transform=\"translate(18,%.1f) rotate(-90)\" text-anchor=\"middle\" font-size=\"12.5\" fill=\"#111\">%s</text>", top + plotH / 2, esc(yLabel)));
            return sb;
        }

        private void tick(StringBuilder sb, double v) {
            double y = y(v);
            sb.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"#e5e7eb\"/>", left, y, left + plotW, y));
            sb.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"end\" fill=\"#111\">%s</text>", left - 7, y + 4, si(v)));
        }

        String end(StringBuilder sb) {
            // legend (wraps)
            double lx = left;
            double ly = top + plotH + 62;
            for (int i = 0; i < series.size(); i++) {
                String name = series.get(i).name();
                double need = 44 + name.length() * 7.0;
                if (lx + need > left + plotW + 10) {
                    lx = left;
                    ly += 18;
                }
                String color = COLORS[i % COLORS.length];
                sb.append(String.format(Locale.ROOT, "<rect x=\"%.1f\" y=\"%.1f\" width=\"14\" height=\"4\" fill=\"%s\"/>", lx, ly - 4, color));
                sb.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%.1f\" fill=\"#111\">%s</text>", lx + 19, ly, esc(name)));
                lx += need;
            }
            return sb.append("</svg>").toString();
        }
    }

    /** Engineering format: 1, 12.5, 340, 2.5k, 18M ... */
    public static String si(double v) {
        double a = Math.abs(v);
        if (a >= 1e9) return trim(v / 1e9) + "G";
        if (a >= 1e6) return trim(v / 1e6) + "M";
        if (a >= 1e3) return trim(v / 1e3) + "k";
        if (a >= 100) return String.format(Locale.ROOT, "%.0f", v);
        if (a >= 10) return trim(v);
        if (a >= 1) return trim(v);
        if (a == 0) return "0";
        return String.format(Locale.ROOT, "%.2g", v);
    }

    private static String trim(double v) {
        String s = String.format(Locale.ROOT, "%.1f", v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    private static double niceMax(double v) {
        if (v <= 0) return 1;
        double exp = Math.pow(10, Math.floor(Math.log10(v)));
        double f = v / exp;
        double nice = f <= 1 ? 1 : f <= 2 ? 2 : f <= 2.5 ? 2.5 : f <= 5 ? 5 : 10;
        return nice * exp;
    }

    private static List<String> wrap(String text, int width) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        StringBuilder cur = new StringBuilder();
        for (String w : text.split(" ")) {
            if (cur.length() + w.length() + 1 > width && cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(' ');
            cur.append(w);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
