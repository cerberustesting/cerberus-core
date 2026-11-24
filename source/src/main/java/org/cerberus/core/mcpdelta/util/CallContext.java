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
package org.cerberus.core.mcpdelta.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Who a tool call is made for, for the call's thread: the MCP session (the Mcp-Session-Id the client sends back),
 * the authenticated Cerberus login and its roles. Roles are null when the transport does not enforce them (the
 * standalone local server); inside the Cerberus webapp they are the caller's Cerberus roles.
 *
 * <p>Each tool call also has its {@link Call}: when it must have answered, what it has done so far (said if it
 * runs out of time) and the images to attach to its answer.
 */
public final class CallContext {

    private static final ThreadLocal<String> SESSION = new ThreadLocal<>();
    private static final ThreadLocal<String> USER = new ThreadLocal<>();
    private static final ThreadLocal<Set<String>> ROLES = new ThreadLocal<>();
    private static final ThreadLocal<Call> CALL = new ThreadLocal<>();

    /** An image attached to a tool answer (MCP image content). */
    public record Image(String mimeType, String base64) {
    }

    /** One tool call: its deadline, what it did so far, and the images it attaches. */
    public static final class Call {
        private final long deadline;
        private volatile String progress;
        private final List<Image> images = new ArrayList<>();
        private long imageBytes;

        public Call(long deadline) {
            this.deadline = deadline;
        }

        public long deadline() {
            return deadline;
        }

        public String progress() {
            return progress;
        }

        public synchronized List<Image> images() {
            return new ArrayList<>(images);
        }
    }

    /** Everything a call's thread carries, to hand it to the thread that does the work. */
    public record Snapshot(String session, String user, Set<String> roles, Call call) {
    }

    private CallContext() {
    }

    public static void set(String session) {
        SESSION.set(session == null || session.isBlank() ? null : session.trim());
    }

    /** The authenticated caller: its login, and its roles (null = not enforced). */
    public static void caller(String login, Set<String> roles) {
        USER.set(login == null || login.isBlank() ? null : login.trim());
        ROLES.set(roles);
    }

    public static String session() {
        return SESSION.get();
    }

    public static String user() {
        return USER.get();
    }

    public static Set<String> roles() {
        return ROLES.get();
    }

    public static Snapshot snapshot() {
        return new Snapshot(SESSION.get(), USER.get(), ROLES.get(), CALL.get());
    }

    public static void restore(Snapshot s) {
        SESSION.set(s.session());
        USER.set(s.user());
        ROLES.set(s.roles());
        CALL.set(s.call());
    }

    public static void begin(Call call) {
        CALL.set(call);
    }

    /** Milliseconds this call has left before it must answer (a long time when no call is under way: tests, tools). */
    public static long remainingMs() {
        Call c = CALL.get();
        return c == null ? Long.MAX_VALUE / 4 : c.deadline - System.currentTimeMillis();
    }

    /** What the call has done that cannot be taken back (applied d4, queued under tag x), said if it runs out of time. */
    public static void progress(String done) {
        Call c = CALL.get();
        if (c != null) {
            c.progress = c.progress == null ? done : c.progress + "; " + done;
        }
    }

    /**
     * Attaches an image to the answer, within a total size an MCP client takes in one answer. False when it does not
     * fit: the caller then says where the file is instead.
     */
    public static boolean attach(Image image) {
        Call c = CALL.get();
        if (c == null) {
            return false;
        }
        synchronized (c) {
            if (c.images.size() >= 4 || c.imageBytes + image.base64().length() > 6_000_000) {
                return false;
            }
            c.images.add(image);
            c.imageBytes += image.base64().length();
            return true;
        }
    }

    public static void clear() {
        SESSION.remove();
        USER.remove();
        ROLES.remove();
        CALL.remove();
    }
}
