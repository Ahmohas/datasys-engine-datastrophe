import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * Turns the benchmark's measurements into the three artifacts the report needs.
 *
 *   java benchmark/BenchReport.java          # reads benchmark/results/
 *   java benchmark/BenchReport.java smoke    # reads benchmark/results-smoke/
 *
 * Writes into the same results directory:
 *   summary.csv         per configuration: median, min, max of the warm runs (milliseconds)
 *   est-vs-actual.md    per configuration and join: estimated and actual rows, as a markdown table
 *   benchmark.png       bars = median runtime, whiskers = min to max of the warm runs
 *   summary.tex, est-vs-actual.tex   the same two tables for \\input{} in LaTeX (booktabs)
 */
public class BenchReport {

    private static final List<String> ORDER = List.of("min", "max", "opt-min", "opt-max");

    public static void main(String[] args) throws IOException {
        System.setProperty("java.awt.headless", "true");
        boolean smoke = args.length > 0 && args[0].equals("smoke");
        Path dir = Path.of("benchmark", smoke ? "results-smoke" : "results");

        // ---- runtimes (warm runs only: repetition > 0) ----
        Map<String, List<Double>> durations = new LinkedHashMap<>();
        Map<String, String> orderOf = new LinkedHashMap<>();
        Map<String, String> modeOf = new LinkedHashMap<>();
        for (String[] r : rows(dir.resolve("measurements.csv"))) {
            if (r[2].equals("true")) {
                continue;
            }
            durations.computeIfAbsent(r[0], k -> new ArrayList<>()).add(Double.parseDouble(r[6]));
            modeOf.put(r[0], r[3]);
            orderOf.put(r[0], r[4]);
        }
        List<String> configs = ORDER.stream().filter(durations::containsKey).toList();
        if (configs.isEmpty()) {
            throw new IllegalStateException("no warm runs in " + dir.resolve("measurements.csv"));
        }

        StringBuilder summary = new StringBuilder("config,mode,joinOrder,warmRuns,medianMs,minMs,maxMs\n");
        Map<String, double[]> stats = new LinkedHashMap<>();
        for (String c : configs) {
            double[] v = durations.get(c).stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double median = median(v);
            stats.put(c, new double[] {median, v[0], v[v.length - 1]});
            summary.append(String.format(Locale.ROOT, "%s,%s,%s,%d,%.1f,%.1f,%.1f%n",
                    c, modeOf.get(c), orderOf.get(c), v.length, median, v[0], v[v.length - 1]));
        }
        Files.writeString(dir.resolve("summary.csv"), summary.toString());

        if (stats.containsKey("min") && stats.containsKey("max")) {
            double[] lo = stats.get("min");
            double[] hi = stats.get("max");
            System.out.printf(Locale.ROOT, "max / min (medians): %.2fx   spreads overlap: %s%n",
                    hi[0] / lo[0], hi[1] <= lo[2] ? "YES (difference not clear)" : "no");
        }

        // ---- estimated vs actual per join ----
        Map<String, Map<String, List<String[]>>> joins = new LinkedHashMap<>();
        for (String[] r : rows(dir.resolve("joins.csv"))) {
            if (r[1].equals("0")) {
                continue;   // cold run
            }
            joins.computeIfAbsent(r[0], k -> new LinkedHashMap<>())
                    .computeIfAbsent(r[2], k -> new ArrayList<>()).add(r);
        }
        StringBuilder md = new StringBuilder();
        md.append("| config | join | tables | estRows | rowsOut | estRows / rowsOut | same in every warm run |\n");
        md.append("|---|---:|---|---:|---:|---:|---|\n");
        for (String c : configs) {
            Map<String, List<String[]>> byJoin = joins.getOrDefault(c, Map.of());
            for (Map.Entry<String, List<String[]>> e : byJoin.entrySet()) {
                List<String[]> list = e.getValue();
                String[] first = list.get(0);
                boolean stable = list.stream().allMatch(
                        x -> x[4].equals(first[4]) && x[7].equals(first[7]));
                double est = Double.parseDouble(first[4]);
                double act = Double.parseDouble(first[7]);
                String ratio = act == 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", est / act);
                md.append(String.format(Locale.ROOT, "| %s | %s | %s | %,.0f | %,.0f | %s | %s |%n",
                        c, e.getKey(), first[3], est, act, ratio, stable ? "yes" : "NO"));
            }
        }
        Files.writeString(dir.resolve("est-vs-actual.md"), md.toString());
        writeLatex(dir, configs, stats, joins);

        chart(dir.resolve("benchmark.png").toFile(), configs, stats, orderOf, modeOf);
        System.out.println("wrote summary.csv/.tex, est-vs-actual.md/.tex and benchmark.png in " + dir);
    }

    /** LaTeX tables (booktabs) for \\input{} in the report: runtimes and estimated vs. actual rows. */
    private static void writeLatex(Path dir, List<String> configs, Map<String, double[]> stats,
                                   Map<String, Map<String, List<String[]>>> joins) throws IOException {
        StringBuilder t = new StringBuilder();
        t.append("\\begin{tabular}{lrrr}\n\\toprule\n");
        t.append("Configuration & Median (ms) & Min (ms) & Max (ms) \\\\\n\\midrule\n");
        for (String c : configs) {
            double[] s = stats.get(c);
            t.append(String.format(Locale.ROOT, "\\texttt{%s} & %,.0f & %,.0f & %,.0f \\\\%n", c, s[0], s[1], s[2]));
        }
        t.append("\\bottomrule\n\\end{tabular}\n");
        Files.writeString(dir.resolve("summary.tex"), t.toString());

        StringBuilder e = new StringBuilder();
        e.append("\\begin{tabular}{lrlrrr}\n\\toprule\n");
        e.append("Configuration & Join & Tables & Estimated & Actual & Est./actual \\\\\n\\midrule\n");
        for (String c : configs) {
            for (Map.Entry<String, List<String[]>> j : joins.getOrDefault(c, Map.of()).entrySet()) {
                String[] f = j.getValue().get(0);
                double est = Double.parseDouble(f[4]);
                double act = Double.parseDouble(f[7]);
                String ratio = act == 0 ? "--" : String.format(Locale.ROOT, "%.2f", est / act);
                e.append(String.format(Locale.ROOT, "\\texttt{%s} & %s & \\texttt{%s} & %,.0f & %,.0f & %s \\\\%n",
                        c, j.getKey(), f[3].replace("+", "{+}"), est, act, ratio));
            }
        }
        e.append("\\bottomrule\n\\end{tabular}\n");
        Files.writeString(dir.resolve("est-vs-actual.tex"), e.toString());
    }

    private static double median(double[] sorted) {
        int n = sorted.length;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
    }

    private static List<String[]> rows(Path csv) throws IOException {
        List<String> lines = Files.readAllLines(csv);
        List<String[]> out = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            if (!line.isBlank()) {
                out.add(line.split(",", -1));
            }
        }
        return out;
    }

    private static void chart(File file, List<String> configs, Map<String, double[]> stats,
                              Map<String, String> orderOf, Map<String, String> modeOf) throws IOException {
        int w = 900, h = 560, left = 110, right = 30, top = 70, bottom = 130;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);

        double maxV = configs.stream().mapToDouble(c -> stats.get(c)[2]).max().orElse(1);
        double axisMax = niceCeil(maxV * 1.08);
        int plotW = w - left - right, plotH = h - top - bottom;

        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 17));
        g.setColor(Color.BLACK);
        g.drawString("Join-order benchmark: SELECT runtime by configuration", left, 34);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        g.setColor(new Color(0x555555));
        g.drawString("bar = median of the warm runs, whiskers = minimum to maximum", left, 54);

        // y axis with grid
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        for (int i = 0; i <= 5; i++) {
            double v = axisMax * i / 5;
            int y = top + plotH - (int) Math.round(plotH * v / axisMax);
            g.setColor(new Color(0xE3E3E3));
            g.drawLine(left, y, left + plotW, y);
            g.setColor(Color.BLACK);
            String label = String.format(Locale.ROOT, "%,.0f", v);
            FontMetrics fm = g.getFontMetrics();
            g.drawString(label, left - 10 - fm.stringWidth(label), y + 4);
        }
        g.setColor(Color.BLACK);
        g.drawLine(left, top, left, top + plotH);
        g.drawLine(left, top + plotH, left + plotW, top + plotH);

        // y axis title
        Graphics2D r = (Graphics2D) g.create();
        r.rotate(-Math.PI / 2);
        r.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        r.drawString("SELECT duration (ms)", -(top + plotH / 2 + 60), 28);
        r.dispose();

        Color[] colors = {new Color(0x2E7D32), new Color(0xC62828), new Color(0x66BB6A), new Color(0xEF5350)};
        int slot = plotW / configs.size();
        int barW = (int) (slot * 0.5);
        for (int i = 0; i < configs.size(); i++) {
            String c = configs.get(i);
            double[] s = stats.get(c);
            int cx = left + slot * i + slot / 2;
            int barH = (int) Math.round(plotH * s[0] / axisMax);
            g.setColor(colors[ORDER.indexOf(c) % colors.length]);
            g.fillRect(cx - barW / 2, top + plotH - barH, barW, barH);
            // whiskers
            int yLo = top + plotH - (int) Math.round(plotH * s[1] / axisMax);
            int yHi = top + plotH - (int) Math.round(plotH * s[2] / axisMax);
            g.setColor(Color.BLACK);
            g.setStroke(new BasicStroke(2f));
            g.drawLine(cx, yLo, cx, yHi);
            g.drawLine(cx - 10, yLo, cx + 10, yLo);
            g.drawLine(cx - 10, yHi, cx + 10, yHi);
            g.setStroke(new BasicStroke(1f));
            // value label
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
            String v = String.format(Locale.ROOT, "%,.0f", s[0]);
            FontMetrics fm = g.getFontMetrics();
            g.drawString(v, cx - fm.stringWidth(v) / 2, yHi - 6);
            // x labels
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
            fm = g.getFontMetrics();
            g.drawString(c, cx - fm.stringWidth(c) / 2, top + plotH + 22);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
            fm = g.getFontMetrics();
            String mode = "-j " + modeOf.get(c);
            g.drawString(mode, cx - fm.stringWidth(mode) / 2, top + plotH + 38);
            // one table per line, so neighbouring labels cannot run into each other
            String[] order = orderOf.get(c) == null ? new String[0] : orderOf.get(c).split("\\+");
            for (int k = 0; k < order.length; k++) {
                String line = (k + 1) + ". " + order[k];
                g.drawString(line, cx - fm.stringWidth(line) / 2, top + plotH + 54 + 12 * k);
            }
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        g.setColor(Color.BLACK);
        String xt = "Configuration (join order below each label, first join on top)";
        g.drawString(xt, left + (plotW - g.getFontMetrics().stringWidth(xt)) / 2, h - 16);
        g.dispose();
        ImageIO.write(img, "png", file);
    }

    private static double niceCeil(double v) {
        double pow = Math.pow(10, Math.floor(Math.log10(v)));
        for (double m : new double[] {1, 2, 2.5, 5, 10}) {
            if (m * pow >= v) {
                return m * pow;
            }
        }
        return 10 * pow;
    }
}
