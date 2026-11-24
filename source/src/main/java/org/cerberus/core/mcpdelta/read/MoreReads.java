/**
 * Cerberus Copyright (C) 2013 - 2026 cerberustesting
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This file is part of Cerberus.
 *
 * Cerberus is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Cerberus is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Cerberus.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.cerberus.core.mcpdelta.read;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.cerberus.core.mcpdelta.Context;
import org.cerberus.core.mcpdelta.McpEndpoint;
import org.cerberus.core.mcpdelta.db.Db;
import org.cerberus.core.mcpdelta.db.Db.Row;
import org.cerberus.core.mcpdelta.doc.DocRenderer;
import org.cerberus.core.mcpdelta.doc.RowMapper;
import org.cerberus.core.mcpdelta.doc.TcDoc;
import org.cerberus.core.mcpdelta.store.Aggregate;
import org.cerberus.core.mcpdelta.store.AggregateStore;
import org.cerberus.core.mcpdelta.store.DbResolver;
import org.cerberus.core.mcpdelta.util.Text;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The reads that are not documents: execution files, executions by criteria, the step library with its
 * duplicates, Cerberus variables, versions and systems.
 */
final class MoreReads {

    private final Context ctx;
    private List<Map<String, String>> variables;

    MoreReads(Context ctx) {
        this.ctx = ctx;
    }

    /**
     * "file:&lt;id&gt;": a text file or log (a window of it), a page source as an outline, a screenshot attached as an image.
     * "file:&lt;id&gt; raw [from=N]": the text as stored, from character N. "file:&lt;id&gt; &lt;search&gt;": the matching lines only.
     */
    String file(String arg, int room) {
        String[] parts = arg.trim().split("\\s+", 2);
        long id;
        try {
            id = Long.parseLong(parts[0].replace("#", ""));
        } catch (NumberFormatException e) {
            return "!! file:<file id> [raw [from=N] | text to search]; read run:<id> lists the files of a run with their ids";
        }
        String rest = parts.length > 1 ? parts[1].trim() : "";
        boolean raw = rest.equalsIgnoreCase("raw") || rest.toLowerCase(Locale.ROOT).startsWith("raw ");
        int from = 0;
        if (raw) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("from=(\\d+)").matcher(rest);
            from = m.find() ? Integer.parseInt(m.group(1)) : 0;
        }
        String search = raw || rest.isEmpty() ? null : rest;
        int start = from;
        return ctx.db.read(c -> {
            Row f = Db.one(c, "SELECT ID, ExeID, Level, FileDesc, Filename, FileType FROM testcaseexecutionfile WHERE ID=?", id);
            if (f == null) {
                return "!! no execution file " + id;
            }
            return render(f, search, raw, start, room);
        });
    }

    private static final List<String> IMAGES = List.of("PNG", "JPG", "JPEG", "GIF", "WEBP");

    private String render(Row f, String search, boolean raw, int from, int room) {
        Path p = Path.of(ctx.config.mediaDir, f.s("Filename"));
        if (!Files.exists(p) && Path.of(f.s("Filename")).isAbsolute()) {
            p = Path.of(f.s("Filename"));
        }
        String head = "file " + f.s("ID") + " · #" + f.s("ExeID") + " · " + f.s("FileDesc") + (f.s("Level").isEmpty() ? "" : " · " + f.s("Level"));
        try {
            if (!Files.exists(p)) {
                return head + "\n!! not found on disk (" + p + ")";
            }
            String type = f.s("FileType").toUpperCase(Locale.ROOT);
            String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
            if (IMAGES.contains(type) || name.matches(".*\\.(png|jpe?g|gif|webp)$")) {
                return head + " · " + image(p);
            }
            if (List.of("MP4", "BIN", "PDF", "ZIP").contains(type) || name.matches(".*\\.(mp4|webm|pdf|zip|bin)$")) {
                return head + " · " + Files.size(p) + " bytes, binary (not readable as text): " + p;
            }
            String text = Files.readString(p, StandardCharsets.UTF_8);
            if (search != null) {
                StringBuilder sb = new StringBuilder(head).append(" · lines containing ").append(Text.quote(search)).append('\n');
                int n = 0;
                String[] lines = text.split("\n");
                for (int i = 0; i < lines.length && sb.length() < room; i++) {
                    if (lines[i].toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT))) {
                        sb.append(i + 1).append(": ").append(Text.truncate(lines[i].strip(), 300)).append('\n');
                        n++;
                    }
                }
                return n == 0 ? head + "\nno line contains " + Text.quote(search) : sb.toString();
            }
            boolean page = "HTML".equals(type) || f.s("FileDesc").toLowerCase(Locale.ROOT).contains("page source");
            if (page && !raw) {
                return head + "\n" + PageHints.outline(text, 150) + "(an outline of the page: file:" + f.s("ID") + " raw gives the HTML as saved,"
                        + " file:" + f.s("ID") + " <text> the lines containing it)";
            }
            int start = Math.min(Math.max(0, from), text.length());
            int end = Math.min(text.length(), start + Math.max(1000, room - head.length() - 200));
            String window = text.substring(start, end);
            String where = start == 0 && end == text.length() ? text.length() + " chars"
                    : "chars " + start + "-" + end + " of " + text.length() + (end < text.length() ? " · next: file:" + f.s("ID") + " raw from=" + end : "");
            return head + " · " + where + "\n" + window;
        } catch (java.io.IOException e) {
            return head + "\n!! cannot read: " + e.getMessage();
        }
    }

    /**
     * Attaches a screenshot to the answer, as the model sees images. A large one is scaled down (1568 px wide at most,
     * what a model looks at anyway) and sent as JPEG, so that an answer stays within what a client accepts.
     */
    private static String image(Path p) throws java.io.IOException {
        byte[] bytes = Files.readAllBytes(p);
        String mime = p.toString().toLowerCase(Locale.ROOT).matches(".*\\.jpe?g$") ? "image/jpeg" : "image/png";
        String size = "";
        try {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
            if (img != null) {
                size = img.getWidth() + "×" + img.getHeight();
                if (img.getWidth() > 1568 || bytes.length > 1_500_000) {
                    int w = Math.min(1568, img.getWidth());
                    int h = Math.max(1, img.getHeight() * w / img.getWidth());
                    java.awt.image.BufferedImage small = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
                    java.awt.Graphics2D g = small.createGraphics();
                    g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(img, 0, 0, w, h, null);
                    g.dispose();
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                    javax.imageio.ImageWriter writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
                    javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
                    param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                    param.setCompressionQuality(0.85f);
                    try (javax.imageio.stream.ImageOutputStream ios = javax.imageio.ImageIO.createImageOutputStream(out)) {
                        writer.setOutput(ios);
                        writer.write(null, new javax.imageio.IIOImage(small, null, null), param);
                    } finally {
                        writer.dispose();
                    }
                    bytes = out.toByteArray();
                    mime = "image/jpeg";
                    size += " shown at " + w + "×" + h;
                }
            }
        } catch (RuntimeException | LinkageError e) {
            // no image toolkit on this server: the file is sent as stored
        }
        boolean attached = org.cerberus.core.mcpdelta.util.CallContext.attach(
                new org.cerberus.core.mcpdelta.util.CallContext.Image(mime, java.util.Base64.getEncoder().encodeToString(bytes)));
        return attached ? "image " + size + " attached" : Files.size(p) + " bytes, image not attached (at most 4 images per answer): " + p;
    }

    /**
     * Executions by criteria, latest first: "executions status=FA env=QA folder=DemoShop testcase=DEMO-001 tag=x country=FR
     * robot=R since=2026-11-01 limit=30 before=&lt;id&gt;". The count is the whole match; before= pages to older ones.
     */
    String executions(String arg) {
        Map<String, String> f = new LinkedHashMap<>();
        for (String tok : arg.trim().split("\\s+")) {
            int eq = tok.indexOf('=');
            if (eq > 0) {
                f.put(tok.substring(0, eq).toLowerCase(Locale.ROOT), tok.substring(eq + 1));
            }
        }
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        Map<String, String> cols = Map.of("status", "ControlStatus", "env", "Environment", "environment", "Environment",
                "folder", "Test", "test", "Test", "testcase", "TestCase", "tag", "Tag", "country", "Country", "robot", "robot");
        List<String> unknown = new ArrayList<>();
        for (Map.Entry<String, String> e : f.entrySet()) {
            String col = cols.get(e.getKey());
            if (col != null) {
                where.append(" AND `").append(col).append("`=?");
                params.add(e.getValue());
            } else if (e.getKey().equals("since")) {
                where.append(" AND Start>=?");
                params.add(e.getValue().length() == 10 ? e.getValue() + " 00:00:00" : e.getValue());
            } else if (!List.of("limit", "before").contains(e.getKey())) {
                unknown.add(e.getKey());
            }
        }
        if (!unknown.isEmpty()) {
            return "!! executions: unknown filter " + String.join(", ", unknown)
                    + " — known: status env country folder testcase tag robot since=YYYY-MM-DD limit=N before=<id>";
        }
        int limit = Math.max(1, Math.min(200, parseInt(f.get("limit"), 30)));
        String before = f.containsKey("before") ? " AND ID<" + parseInt(f.get("before"), Integer.MAX_VALUE) : "";
        return ctx.db.read(c -> {
            Row count = Db.one(c, "SELECT COUNT(*) n FROM testcaseexecution" + where, params.toArray());
            List<Row> rows = Db.query(c, "SELECT ID, Test, TestCase, Environment, Country, ControlStatus, ControlMessage, Tag, Start FROM testcaseexecution"
                    + where + before + " ORDER BY ID DESC LIMIT " + (limit + 1), params.toArray());
            if (rows.isEmpty()) {
                return "no execution matches " + f;
            }
            boolean older = rows.size() > limit;
            if (older) {
                rows = rows.subList(0, limit);
            }
            StringBuilder sb = new StringBuilder("executions ").append(f.isEmpty() ? "" : f.toString()).append(" — ")
                    .append(count == null ? "?" : count.s("n")).append(" match, ").append(rows.size()).append(" shown, latest first\n");
            for (Row r : rows) {
                sb.append(String.format("%-3s", r.s("ControlStatus"))).append(" #").append(r.s("ID")).append(' ').append(r.s("Test")).append('/')
                        .append(r.s("TestCase")).append(' ').append(r.s("Environment")).append('/').append(r.s("Country"))
                        .append(' ').append(r.s("Start").length() >= 16 ? r.s("Start").substring(5, 16) : r.s("Start"))
                        .append(" · ").append(r.s("Tag")).append("  ").append(Text.truncate(ExecutionReader.clean(r.s("ControlMessage")), 80)).append('\n');
            }
            if (older) {
                StringBuilder next = new StringBuilder("executions");
                f.forEach((k, v) -> {
                    if (!k.equals("before")) {
                        next.append(' ').append(k).append('=').append(v);
                    }
                });
                sb.append("… older: read \"").append(next).append(" before=").append(rows.get(rows.size() - 1).s("ID")).append("\"\n");
            }
            return sb.toString();
        });
    }

    /** Library steps, who uses them, and the ones that duplicate each other. */
    String library(String filter) {
        return ctx.db.read(c -> {
            StringBuilder sql = new StringBuilder("SELECT s.Test, s.Testcase, s.StepId, s.Description, t.Application, a.`System`,"
                    + " (SELECT COUNT(*) FROM testcasestep u WHERE u.IsUsingLibraryStep=1 AND u.LibraryStepTest=s.Test"
                    + " AND u.LibraryStepTestcase=s.Testcase AND u.LibraryStepStepId=s.StepId) used"
                    + " FROM testcasestep s JOIN testcase t ON t.Test=s.Test AND t.Testcase=s.Testcase"
                    + " LEFT JOIN application a ON a.Application=t.Application WHERE s.IsLibraryStep=1");
            List<Object> params = new ArrayList<>();
            if (!Text.isBlank(filter)) {
                sql.append(" AND (s.Test=? OR a.`System`=? OR s.Description LIKE ?)");
                params.add(filter);
                params.add(filter);
                params.add("%" + filter + "%");
            }
            sql.append(" ORDER BY s.Test, s.Testcase, s.Sort LIMIT 2001");
            List<Row> rows = Db.query(c, sql.toString(), params.toArray());
            boolean capped = rows.size() > 2000;
            if (capped) {
                rows = rows.subList(0, 2000);
            }
            if (rows.isEmpty()) {
                return "no library step" + (Text.isBlank(filter) ? "" : " matching " + filter);
            }
            DbResolver resolver = new DbResolver(c, ctx.catalog);
            Map<String, List<String>> bySignature = new LinkedHashMap<>();
            StringBuilder sb = new StringBuilder("library steps — ").append(rows.size()).append(capped ? " (the first 2000: give a folder or a system, library:<folder>)" : "").append('\n');
            Map<String, Aggregate> loaded = new LinkedHashMap<>();
            for (Row r : rows) {
                Integer pos = resolver.stepPosition(r.s("Test"), r.s("Testcase"), r.i("StepId"));
                String use = r.s("Test") + "/" + r.s("Testcase") + "#" + (pos == null ? "?" : pos);
                sb.append("  ").append(use).append("  ").append(Text.truncate(r.s("Description"), 60)).append("  · used ")
                        .append(r.s("used")).append("×").append(r.s("System").isEmpty() ? "" : " · " + r.s("System")).append('\n');
                Aggregate a = loaded.computeIfAbsent(r.s("Test") + "/" + r.s("Testcase"), k -> {
                    try {
                        return AggregateStore.load(c, r.s("Test"), r.s("Testcase"), false);
                    } catch (SQLException e) {
                        throw new Db.DbException(e);
                    }
                });
                if (a != null && pos != null) {
                    TcDoc d = RowMapper.toDoc(a, resolver, false);
                    TcDoc.Step st = d.steps.get(pos - 1);
                    StringBuilder sig = new StringBuilder();
                    for (TcDoc.Item it : st.actions) {
                        sig.append(DocRenderer.itemBlock(it)).append('\n');
                    }
                    if (sig.length() > 0) {
                        bySignature.computeIfAbsent(sig.toString(), k -> new ArrayList<>()).add(use);
                    }
                }
            }
            List<String> dups = new ArrayList<>();
            for (List<String> same : bySignature.values()) {
                if (same.size() > 1) {
                    dups.add(String.join(" = ", same));
                }
            }
            if (!dups.isEmpty()) {
                sb.append("duplicates (same actions): ").append(String.join("; ", dups)).append('\n');
            }
            return sb.append("use one in a step: step N use=\"Folder/Testcase#n\": title").toString();
        });
    }

    /** Cerberus variables (%system.X%, %object.x.value%...), all or by family / search text. */
    String variables(String filter) {
        if (variables == null) {
            try (InputStream in = MoreReads.class.getClassLoader().getResourceAsStream("mcpdelta/catalog/variables.json")) {
                variables = new ObjectMapper().readValue(in, new TypeReference<>() {
                });
            } catch (Exception e) {
                return "!! variable catalog unavailable: " + e.getMessage();
            }
        }
        String q = Text.nz(filter).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        String family = null;
        int n = 0;
        for (Map<String, String> v : variables) {
            boolean match = q.isEmpty() || v.get("family").equalsIgnoreCase(q) || v.get("name").toLowerCase(Locale.ROOT).contains(q)
                    || Text.nz(v.get("description")).toLowerCase(Locale.ROOT).contains(q);
            if (!match) {
                continue;
            }
            if (!v.get("family").equals(family)) {
                family = v.get("family");
                sb.append(family).append('\n');
            }
            sb.append("  ").append(v.get("name")).append(" — ").append(v.get("description"));
            if (!Text.isBlank(v.get("availability")) && !"Resolved on every execution.".equals(v.get("availability"))) {
                sb.append(" (").append(v.get("availability")).append(')');
            }
            sb.append('\n');
            n++;
        }
        return n == 0 ? "no variable matches " + filter : sb.toString();
    }

    String version() {
        return ctx.db.read(c -> {
            Row v = Db.one(c, "SELECT Value FROM myversion WHERE `Key`='database'");
            return "MCP Delta " + McpEndpoint.VERSION + " · Cerberus database version " + (v == null ? "?" : v.s("Value"));
        });
    }

    String systems() {
        return ctx.db.read(c -> {
            StringBuilder sb = new StringBuilder("systems\n");
            for (Row r : Db.query(c, "SELECT i.value sys, (SELECT COUNT(*) FROM application a WHERE a.`System`=i.value) apps FROM invariant i"
                    + " WHERE i.idname='SYSTEM' ORDER BY i.sort, i.value")) {
                sb.append("  ").append(r.s("sys")).append("  ").append(r.s("apps")).append(" application(s)\n");
            }
            return sb.append("a user's active systems: read context:<login>; testcases of a system: read system:<name>").toString();
        });
    }

    private static int parseInt(String v, int def) {
        try {
            return v == null ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
