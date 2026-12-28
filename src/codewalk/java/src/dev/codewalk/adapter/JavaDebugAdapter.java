package dev.codewalk.adapter;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.CharValue;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.jdi.request.StepRequest;
import dev.codewalk.runner.Json;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small Debug Adapter Protocol server for the JVM, built on JDI.
 *
 * <p>It implements the part of DAP the Codewalk engine uses (launch, function
 * breakpoints, uncaught exceptions, step in/over/out, stack, locals, exception
 * info) plus Codewalk's side-effect boundaries: at the entry of a boundary
 * method it forces an early return with the stubbed value, or throws the
 * stubbed exception, so the real call never happens.
 *
 * <p>Requests come on stdin and responses and events go to stdout, framed with
 * Content-Length headers. Diagnostics go to stderr.
 */
public final class JavaDebugAdapter {
    static final String RUNNER_PKG = "dev.codewalk.";
    static final String BOUNDARY_CLASS = "dev.codewalk.runner.Boundaries";
    static final List<String> DEFAULT_STEP_FILTERS = Arrays.asList(
            "java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*", "dev.codewalk.*", "kotlin.*", "kotlinx.*",
            "jakarta.*", "org.springframework.*", "org.slf4j.*", "ch.qos.logback.*", "org.apache.*",
            "com.fasterxml.*", "lombok.*", "org.hibernate.*", "io.micrometer.*", "reactor.*", "io.netty.*",
            "org.junit.*", "org.mockito.*", "net.bytebuddy.*", "com.google.common.*", "groovy.*", "scala.*");

    static final boolean DEBUG = System.getenv("CODEWALK_DEBUG") != null;
    private final PrintStream out;
    private final PrintStream log = System.err;
    private final Object writeLock = new Object();
    private int seq = 1;

    private VirtualMachine vm;
    private Process process;
    private EventRequestManager erm;
    private Map<String, Object> spec = Collections.emptyMap();
    private final List<String> sourceRoots = new ArrayList<String>();
    private final List<String> stepFilters = new ArrayList<String>(DEFAULT_STEP_FILTERS);
    private final Map<String, String> sourceCache = new HashMap<String, String>();

    // Breakpoints on the walkthrough's entry method.
    private final List<String> entryNames = new ArrayList<String>();
    private final List<EventRequest> entryRequests = new ArrayList<EventRequest>();
    // Boundaries: normalized target "pkg.Class.method" -> config.
    private final Map<String, Map<String, Object>> boundaries = new LinkedHashMap<String, Map<String, Object>>();
    private final Map<String, List<Map<String, Object>>> replay = new HashMap<String, List<Map<String, Object>>>();
    private final List<Map<String, Object>> recording = new ArrayList<Map<String, Object>>();
    private final Map<EventRequest, String> boundaryRequests = new HashMap<EventRequest, String>();
    private final List<PendingExit> pendingExits = new ArrayList<PendingExit>();

    private ExceptionRequest exceptionRequest;
    private MethodExitRequest returnWatch;
    private final List<String[]> returns = new ArrayList<String[]>(); // {frameCount, name, value}
    private ObjectReference lastException;
    private ThreadReference stoppedThread;
    private final Map<Integer, Object[]> frameIds = new HashMap<Integer, Object[]>(); // id -> {thread, index}
    private int nextFrameId = 1;
    private volatile boolean configured;
    private volatile boolean terminated;

    private static final class PendingExit {
        final ThreadReference thread;
        final int frameCount;
        final Method method;
        final Map<String, Object> call;
        final MethodExitRequest request;

        PendingExit(ThreadReference thread, int frameCount, Method method, Map<String, Object> call, MethodExitRequest request) {
            this.thread = thread;
            this.frameCount = frameCount;
            this.method = method;
            this.call = call;
            this.request = request;
        }
    }

    /** CODEWALK_DEBUG=/path/to/file logs every JDI event there. */
    static void debug(String line) {
        try {
            Files.write(Paths.get(System.getenv("CODEWALK_DEBUG")), (line + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.APPEND, StandardOpenOption.CREATE);
        } catch (IOException ignored) {
            // debugging only
        }
    }

    JavaDebugAdapter(PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        PrintStream protocol = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), false, "UTF-8");
        System.setOut(System.err); // nothing else may write to the protocol stream
        new JavaDebugAdapter(protocol).serve(new BufferedInputStream(System.in));
    }

    // ------------------------------------------------------------------ wire

    void serve(InputStream in) throws IOException {
        while (true) {
            String body = readMessage(in);
            if (body == null) break;
            @SuppressWarnings("unchecked")
            Map<String, Object> msg = (Map<String, Object>) Json.parse(body);
            if (!"request".equals(msg.get("type"))) continue;
            String command = (String) msg.get("command");
            @SuppressWarnings("unchecked")
            Map<String, Object> arguments = msg.get("arguments") instanceof Map ? (Map<String, Object>) msg.get("arguments") : new HashMap<String, Object>();
            Object result;
            try {
                result = handle(command, arguments);
                respond(msg, true, null, result);
            } catch (Throwable t) {
                if (!(t instanceof Failure)) t.printStackTrace(log);
                respond(msg, false, t.getClass().getSimpleName() + ": " + t.getMessage(), null);
            }
            if ("disconnect".equals(command)) break;
        }
        shutdown();
    }

    static final class Failure extends RuntimeException {
        Failure(String message) { super(message); }
    }

    static String readMessage(InputStream in) throws IOException {
        int length = -1;
        StringBuilder line = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) return null;
            if (c == '\n') {
                String header = line.toString().trim();
                line.setLength(0);
                if (header.isEmpty()) {
                    if (length >= 0) break;
                    continue;
                }
                int colon = header.indexOf(':');
                if (colon > 0 && header.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                    length = Integer.parseInt(header.substring(colon + 1).trim());
                }
            } else if (c != '\r') {
                line.append((char) c);
            }
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) return null;
            read += n;
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    void send(Map<String, Object> message) {
        synchronized (writeLock) {
            message.put("seq", seq++);
            byte[] body = Json.write(message).getBytes(StandardCharsets.UTF_8);
            try {
                OutputStream os = out;
                os.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                os.write(body);
                os.flush();
            } catch (IOException e) {
                terminated = true;
            }
        }
    }

    void respond(Map<String, Object> request, boolean success, String message, Object body) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", "response");
        m.put("request_seq", request.get("seq"));
        m.put("command", request.get("command"));
        m.put("success", success);
        if (message != null) m.put("message", message);
        if (body != null) m.put("body", body);
        send(m);
    }

    void event(String name, Map<String, Object> body) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", "event");
        m.put("event", name);
        if (body != null) m.put("body", body);
        send(m);
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int k = 0; k + 1 < kv.length; k += 2) m.put((String) kv[k], kv[k + 1]);
        return m;
    }

    // -------------------------------------------------------------- requests

    @SuppressWarnings("unchecked")
    Object handle(String command, Map<String, Object> args) throws Exception {
        switch (command) {
            case "initialize":
                return map("supportsConfigurationDoneRequest", true, "supportsFunctionBreakpoints", true,
                        "supportsExceptionInfoRequest", true, "supportsTerminateRequest", true);
            case "launch":
                launch(args);
                return null;
            case "setBreakpoints":
                // Codewalk enters Java code through function breakpoints only.
                return map("breakpoints", new ArrayList<Object>());
            case "setFunctionBreakpoints":
                return setFunctionBreakpoints((List<Object>) args.get("breakpoints"));
            case "setExceptionBreakpoints":
                setExceptionBreakpoints((List<Object>) args.get("filters"));
                return null;
            case "configurationDone":
                configured = true;
                vm.resume();
                return null;
            case "threads":
                return threads();
            case "stackTrace":
                return stackTrace(thread(args));
            case "scopes":
                return map("scopes", Collections.singletonList(map("name", "Locals", "presentationHint", "locals",
                        "variablesReference", ((Number) args.get("frameId")).intValue(), "expensive", false)));
            case "variables":
                return variables(((Number) args.get("variablesReference")).intValue());
            case "next":
                step(thread(args), StepRequest.STEP_OVER);
                return null;
            case "stepIn":
                step(thread(args), StepRequest.STEP_INTO);
                return null;
            case "stepOut":
                step(thread(args), StepRequest.STEP_OUT);
                return null;
            case "continue":
                resume();
                return map("allThreadsContinued", true);
            case "exceptionInfo":
                return exceptionInfo();
            case "terminate":
            case "disconnect":
                return null;
            default:
                throw new Failure("unsupported request '" + command + "'");
        }
    }

    ThreadReference thread(Map<String, Object> args) {
        Object id = args.get("threadId");
        if (vm == null) throw new Failure("not launched");
        for (ThreadReference t : vm.allThreads()) {
            if (id != null && t.uniqueID() == ((Number) id).longValue()) return t;
        }
        if (stoppedThread != null) return stoppedThread;
        throw new Failure("no thread " + id);
    }

    @SuppressWarnings("unchecked")
    void launch(Map<String, Object> args) throws Exception {
        String specPath = (String) args.get("spec");
        spec = (Map<String, Object>) Json.parse(new String(Files.readAllBytes(Paths.get(specPath)), StandardCharsets.UTF_8));
        for (Object root : list(spec.get("source_paths"))) sourceRoots.add((String) root);
        for (Object filter : list(spec.get("step_filters"))) stepFilters.add((String) filter);
        for (Object b : list(spec.get("boundaries"))) {
            Map<String, Object> boundary = (Map<String, Object>) b;
            boundaries.put(normalize((String) boundary.get("target")), boundary);
        }
        Object replayPath = spec.get("replay");
        if (replayPath instanceof String) {
            Map<String, Object> rec = (Map<String, Object>) Json.parse(new String(Files.readAllBytes(Paths.get((String) replayPath)), StandardCharsets.UTF_8));
            for (Object c : list(rec.get("calls"))) {
                Map<String, Object> call = (Map<String, Object>) c;
                String key = normalize((String) call.get("target"));
                if (!replay.containsKey(key)) replay.put(key, new ArrayList<Map<String, Object>>());
                replay.get(key).add(call);
            }
        }

        ListeningConnector connector = null;
        for (Connector c : Bootstrap.virtualMachineManager().listeningConnectors()) {
            if (c.name().equals("com.sun.jdi.SocketListen")) connector = (ListeningConnector) c;
        }
        if (connector == null) throw new Failure("this JDK has no socket debugging connector");
        Map<String, Connector.Argument> cargs = connector.defaultArguments();
        cargs.get("port").setValue("0");
        if (cargs.containsKey("localAddress")) cargs.get("localAddress").setValue("127.0.0.1");
        String address = connector.startListening(cargs);
        String port = address.substring(address.lastIndexOf(':') + 1);

        List<String> cmd = new ArrayList<String>();
        cmd.add(spec.get("java") instanceof String ? (String) spec.get("java") : "java");
        cmd.add("-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:" + port);
        for (Object a : list(spec.get("vm_args"))) cmd.add((String) a);
        StringBuilder cp = new StringBuilder();
        for (Object entry : list(spec.get("classpath"))) {
            if (cp.length() > 0) cp.append(File.pathSeparator);
            cp.append(entry);
        }
        cmd.add("-cp");
        cmd.add(cp.toString());
        cmd.add("dev.codewalk.runner.Bootstrap");
        cmd.add(specPath);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (spec.get("cwd") instanceof String) pb.directory(new File((String) spec.get("cwd")));
        process = pb.start();
        pump(process.getInputStream(), "stdout");
        pump(process.getErrorStream(), "stderr");
        try {
            cargs.get("timeout").setValue("30000");
        } catch (Exception ignored) {
            // older JDKs have no timeout argument
        }
        try {
            vm = connector.accept(cargs);
        } catch (IOException e) {
            String why = process.isAlive() ? "" : " The JVM exited with code " + process.exitValue() + ".";
            throw new Failure("the JVM did not connect to the debugger." + why);
        } finally {
            try { connector.stopListening(cargs); } catch (Exception ignored) { /* already stopped */ }
        }
        erm = vm.eventRequestManager();
        watchClasses(Collections.singletonList(BOUNDARY_CLASS + ".call"));
        if (!boundaries.isEmpty()) {
            // Any loaded class may implement or extend a boundary's type.
            ClassPrepareRequest all = erm.createClassPrepareRequest();
            for (String filter : stepFilters) all.addClassExclusionFilter(filter);
            all.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            all.enable();
        }
        Thread loop = new Thread(new Runnable() {
            @Override
            public void run() { eventLoop(); }
        }, "codewalk-jdi-events");
        loop.setDaemon(true);
        loop.start();
        event("initialized", null);
        event("process", map("name", "java", "startMethod", "launch"));
    }

    static List<Object> list(Object value) {
        if (value instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object> l = (List<Object>) value;
            return l;
        }
        return Collections.emptyList();
    }

    /** "a.b.C#m", "a.b.C:m", "a.b.C.m" and "a.b.C$D.m" all become "a.b.C.m" or "a.b.C.D.m". */
    static String normalize(String target) {
        return target.replace('#', '.').replace(':', '.').replace('$', '.');
    }

    void pump(final InputStream stream, final String category) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while ((n = stream.read(buf)) > 0) {
                        event("output", map("category", category, "output", new String(buf, 0, n, StandardCharsets.UTF_8)));
                    }
                } catch (IOException ignored) {
                    // the process ended
                }
            }
        }, "codewalk-" + category);
        t.setDaemon(true);
        t.start();
    }

    Object setFunctionBreakpoints(List<Object> breakpoints) {
        for (EventRequest r : entryRequests) erm.deleteEventRequest(r);
        entryRequests.clear();
        entryNames.clear();
        List<Object> result = new ArrayList<Object>();
        for (Object b : breakpoints) {
            @SuppressWarnings("unchecked")
            String name = normalize((String) ((Map<String, Object>) b).get("name"));
            entryNames.add(name);
            result.add(map("verified", true));
        }
        if (!entryNames.isEmpty()) watchClasses(entryNames);
        return map("breakpoints", result);
    }

    /** Sets breakpoints for these "pkg.Class.method" names now or when the class loads. */
    void watchClasses(List<String> targets) {
        for (String target : targets) {
            String cls = target.substring(0, target.lastIndexOf('.'));
            for (String candidate : binaryNames(cls)) {
                ClassPrepareRequest prepare = erm.createClassPrepareRequest();
                prepare.addClassFilter(candidate);
                prepare.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                prepare.enable();
                for (ReferenceType type : vm.classesByName(candidate)) classPrepared(type);
            }
        }
    }

    /** "a.Outer.Inner" may be the class a.Outer$Inner. */
    static List<String> binaryNames(String cls) {
        List<String> names = new ArrayList<String>();
        names.add(cls);
        String c = cls;
        int dot;
        while ((dot = c.lastIndexOf('.')) > 0 && Character.isUpperCase(c.charAt(c.lastIndexOf('.', dot - 1) + 1))) {
            c = c.substring(0, dot) + "$" + c.substring(dot + 1);
            names.add(c);
        }
        return names;
    }

    private final java.util.Set<ReferenceType> prepared = new java.util.HashSet<ReferenceType>();

    void classPrepared(ReferenceType type) {
        if (!prepared.add(type)) return;
        String cls = type.name().replace('$', '.');
        for (Method m : type.methods()) {
            if (m.isAbstract() || m.isNative()) continue;
            String full = cls + "." + m.name();
            if (entryNames.contains(full)) {
                BreakpointRequest bp = erm.createBreakpointRequest(firstLine(m));
                bp.setSuspendPolicy(EventRequest.SUSPEND_ALL);
                bp.enable();
                entryRequests.add(bp);
            }
            String boundary = type.name().equals(BOUNDARY_CLASS) ? (m.name().equals("call") ? "" : null) : boundaryFor(type, m);
            if (boundary != null) {
                BreakpointRequest bp = erm.createBreakpointRequest(m.location());
                bp.setSuspendPolicy(EventRequest.SUSPEND_ALL);
                bp.enable();
                boundaryRequests.put(bp, boundary);
            }
        }
    }

    /** The configured boundary this method is, directly or by overriding/implementing it. */
    String boundaryFor(ReferenceType type, Method m) {
        if (m.isStatic() && !boundaries.containsKey(type.name().replace('$', '.') + "." + m.name())) return null;
        List<ReferenceType> supers = new ArrayList<ReferenceType>();
        supers.add(type);
        if (type instanceof ClassType) {
            for (ClassType c = ((ClassType) type).superclass(); c != null; c = c.superclass()) supers.add(c);
            supers.addAll(((ClassType) type).allInterfaces());
        }
        for (ReferenceType t : supers) {
            String key = t.name().replace('$', '.') + "." + m.name();
            if (boundaries.containsKey(key)) return key;
        }
        return null;
    }

    static Location firstLine(Method m) {
        try {
            List<Location> lines = m.allLineLocations();
            if (!lines.isEmpty()) return lines.get(0);
        } catch (AbsentInformationException ignored) {
            // compiled without line numbers
        }
        return m.location();
    }

    void setExceptionBreakpoints(List<Object> filters) {
        if (exceptionRequest != null) {
            erm.deleteEventRequest(exceptionRequest);
            exceptionRequest = null;
        }
        if (filters != null && !filters.isEmpty()) {
            exceptionRequest = erm.createExceptionRequest(null, true, true);
            exceptionRequest.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            exceptionRequest.enable();
        }
    }

    Object threads() {
        List<Object> threads = new ArrayList<Object>();
        for (ThreadReference t : vm.allThreads()) threads.add(map("id", t.uniqueID(), "name", t.name()));
        return map("threads", threads);
    }

    Object stackTrace(ThreadReference thread) throws Exception {
        List<Object> frames = new ArrayList<Object>();
        List<StackFrame> stack = thread.frames();
        for (int k = 0; k < stack.size(); k++) {
            Location loc = stack.get(k).location();
            int id = nextFrameId++;
            frameIds.put(id, new Object[] {thread, k});
            Map<String, Object> frame = map("id", id, "name", frameName(loc), "line", Math.max(0, loc.lineNumber()), "column", 1);
            String path = sourcePath(loc);
            if (path != null) frame.put("source", map("name", new File(path).getName(), "path", path));
            frames.add(frame);
        }
        return map("stackFrames", frames, "totalFrames", frames.size());
    }

    static String frameName(Location loc) {
        String cls = loc.declaringType().name();
        cls = cls.substring(cls.lastIndexOf('.') + 1);
        int lambda = cls.indexOf("$$Lambda");
        if (lambda > 0) cls = cls.substring(0, lambda);
        String method = loc.method().name();
        if (method.startsWith("lambda$")) {
            String[] parts = method.split("\\$");
            method = (parts.length > 1 ? parts[1] : "lambda") + " λ";
        }
        if (method.equals("<init>")) method = "new";
        return cls.replace('$', '.') + "." + method;
    }

    /** The source file for a location, from the configured source roots. Null for JDK and library code. */
    String sourcePath(Location loc) {
        String rel;
        try {
            rel = loc.sourcePath();
        } catch (AbsentInformationException e) {
            return null;
        }
        if (loc.declaringType().name().startsWith(RUNNER_PKG)) return null;
        if (sourceCache.containsKey(rel)) return sourceCache.get(rel);
        String found = null;
        for (String root : sourceRoots) {
            Path p = Paths.get(root, rel);
            if (Files.isRegularFile(p)) {
                found = p.toAbsolutePath().normalize().toString();
                break;
            }
        }
        sourceCache.put(rel, found);
        return found;
    }

    Object variables(int frameId) throws Exception {
        Object[] ref = frameIds.get(frameId);
        List<Object> vars = new ArrayList<Object>();
        if (ref == null) return map("variables", vars);
        ThreadReference thread = (ThreadReference) ref[0];
        int index = (Integer) ref[1];
        StackFrame frame = thread.frame(index);
        Map<String, Value> values = new LinkedHashMap<String, Value>();
        ObjectReference self = frame.thisObject();
        if (self != null && !frame.location().method().name().startsWith("lambda$")) values.put("this", self);
        try {
            for (LocalVariable v : frame.visibleVariables()) values.put(v.name(), frame.getValue(v));
        } catch (AbsentInformationException e) {
            List<Value> argValues = frame.getArgumentValues();
            for (int k = 0; k < argValues.size(); k++) values.put("arg" + k, argValues.get(k));
        }
        if (index == 0) {
            int depth = thread.frameCount();
            for (String[] r : returns) {
                if (Integer.parseInt(r[0]) == depth + 1) vars.add(map("name", "(return) " + r[1], "value", r[2], "variablesReference", 0));
            }
        }
        Renderer renderer = new Renderer(thread);
        // Rendering may call toString(): re-read the frame afterwards, since invoking resumes the thread briefly.
        Map<String, String> rendered = new LinkedHashMap<String, String>();
        for (Map.Entry<String, Value> e : values.entrySet()) rendered.put(e.getKey(), renderer.render(e.getValue(), 0));
        for (Map.Entry<String, String> e : rendered.entrySet()) {
            Value v = values.get(e.getKey());
            vars.add(map("name", e.getKey(), "value", e.getValue(), "type", v == null ? "null" : v.type().name(), "variablesReference", 0));
        }
        return map("variables", vars);
    }

    void step(ThreadReference thread, int depth) {
        for (StepRequest r : new ArrayList<StepRequest>(erm.stepRequests())) erm.deleteEventRequest(r);
        skipOut = null;
        createStep(thread, depth);
        returns.clear();
        watchReturns(thread);
        resume();
    }

    private StepRequest skipOut;

    StepRequest createStep(ThreadReference thread, int depth) {
        StepRequest req = erm.createStepRequest(thread, StepRequest.STEP_LINE, depth);
        for (String filter : stepFilters) req.addClassExclusionFilter(filter);
        req.addCountFilter(1);
        req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        req.enable();
        return req;
    }

    /** Record accessors and constructors, and one-line getters and setters. */
    boolean trivial(Method m) {
        ReferenceType type = m.declaringType();
        boolean record = type instanceof ClassType && ((ClassType) type).superclass() != null
                && ((ClassType) type).superclass().name().equals("java.lang.Record");
        int lines;
        try {
            java.util.Set<Integer> distinct = new java.util.HashSet<Integer>();
            for (Location l : m.allLineLocations()) distinct.add(l.lineNumber());
            lines = distinct.size();
        } catch (AbsentInformationException e) {
            lines = 0;
        }
        if (record && lines <= 1 && (m.isConstructor() || (m.argumentTypeNames().isEmpty() && type.fieldByName(m.name()) != null))) {
            return true;
        }
        if (m.name().matches("(get|is|set)[A-Z].*") && vm.canGetBytecodes()) {
            return m.bytecodes().length <= 10;
        }
        return false;
    }

    /** While stepping, note what the user's methods return, so the engine can show it. */
    void watchReturns(ThreadReference thread) {
        if (returnWatch != null) erm.deleteEventRequest(returnWatch);
        returnWatch = erm.createMethodExitRequest();
        returnWatch.addThreadFilter(thread);
        for (String filter : stepFilters) returnWatch.addClassExclusionFilter(filter);
        returnWatch.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        if (vm.canGetMethodReturnValues()) returnWatch.enable();
    }

    void resume() {
        stoppedThread = null;
        frameIds.clear();
        vm.resume();
    }

    Object exceptionInfo() {
        if (lastException == null) return map("exceptionId", "Exception", "breakMode", "unhandled");
        String type = lastException.referenceType().name();
        String message = "";
        if (stoppedThread != null) {
            Value m = new Renderer(stoppedThread).invoke(lastException, "getMessage", "()Ljava/lang/String;");
            if (m instanceof StringReference) message = ((StringReference) m).value();
        }
        return map("exceptionId", type, "description", message, "breakMode", "unhandled");
    }

    // ---------------------------------------------------------------- events

    void eventLoop() {
        try {
            while (!terminated) {
                EventSet set = vm.eventQueue().remove();
                if (DEBUG) debug(String.valueOf(set));
                String stopReason = null;
                ThreadReference stopThread = null;
                boolean vmStart = false;
                boolean stepping = false;
                for (Event e : set) stepping |= e instanceof StepEvent;
                // Boundaries first: when a step lands on an intercepted call, the step is replaced.
                boolean intercepted = false;
                for (Event e : set) {
                    if (e instanceof BreakpointEvent && boundaryRequests.containsKey(e.request())) {
                        intercepted |= onBoundary((BreakpointEvent) e, boundaryRequests.get(e.request()), stepping);
                    }
                }
                for (Event e : set) {
                    if (e instanceof VMDeathEvent || e instanceof VMDisconnectEvent) {
                        finish();
                        return;
                    } else if (e instanceof com.sun.jdi.event.VMStartEvent) {
                        vmStart = true;
                    } else if (e instanceof ClassPrepareEvent) {
                        classPrepared(((ClassPrepareEvent) e).referenceType());
                    } else if (e instanceof BreakpointEvent) {
                        BreakpointEvent bp = (BreakpointEvent) e;
                        if (entryRequests.contains(bp.request())) {
                            stopReason = "function breakpoint";
                            stopThread = bp.thread();
                        }
                    } else if (e instanceof StepEvent) {
                        StepEvent step = (StepEvent) e;
                        erm.deleteEventRequest(step.request());
                        if (intercepted) continue;
                        if (step.request() == skipOut) {
                            // Back from a skipped method in the middle of a line: carry on with the rest of it.
                            skipOut = null;
                            createStep(step.thread(), StepRequest.STEP_INTO);
                        } else if (sourcePath(step.location()) == null || trivial(step.location().method())) {
                            // Code we have no source for, or a plain getter: step back out, like "skip simple getters".
                            skipOut = createStep(step.thread(), StepRequest.STEP_OUT);
                        } else {
                            stopReason = "step";
                            stopThread = step.thread();
                        }
                    } else if (e instanceof ExceptionEvent) {
                        ExceptionEvent ex = (ExceptionEvent) e;
                        if (reportable(ex)) {
                            stopReason = "exception";
                            stopThread = ex.thread();
                            lastException = ex.exception();
                        }
                    } else if (e instanceof MethodExitEvent) {
                        onMethodExit((MethodExitEvent) e);
                    }
                }
                if (vmStart && !configured) continue; // resumed by configurationDone
                if (stopReason != null && stopThread != null) {
                    for (StepRequest r : new ArrayList<StepRequest>(erm.stepRequests())) erm.deleteEventRequest(r);
                    if (returnWatch != null) returnWatch.disable();
                    stoppedThread = stopThread;
                    event("stopped", map("reason", stopReason, "threadId", stopThread.uniqueID(), "allThreadsStopped", true));
                } else {
                    set.resume();
                }
            }
        } catch (InterruptedException | com.sun.jdi.VMDisconnectedException e) {
            finish();
        } catch (Throwable t) {
            t.printStackTrace(log);
            finish();
        }
    }

    /** Uncaught by the user's code: nobody catches it, or only the Codewalk bootstrap and reflection do. */
    boolean reportable(ExceptionEvent ex) {
        Location thrown = ex.location();
        if (thrown.declaringType().name().startsWith(RUNNER_PKG)) return false;
        Location caught = ex.catchLocation();
        if (caught == null) return true;
        String catcher = caught.declaringType().name();
        if (!(catcher.startsWith(RUNNER_PKG) || catcher.startsWith("jdk.internal.reflect.") || catcher.startsWith("java.lang.reflect.")
                || catcher.startsWith("sun.reflect."))) {
            return false;
        }
        // Thrown somewhere in the user's call tree, not while Codewalk set things up.
        try {
            for (StackFrame f : ex.thread().frames()) {
                String name = f.location().declaringType().name();
                if (name.startsWith("dev.codewalk.runner.Bootstrap")) return true;
                if (name.startsWith(RUNNER_PKG)) return false;
            }
        } catch (IncompatibleThreadStateException ignored) {
            // fall through
        }
        return true;
    }

    void finish() {
        if (terminated) return;
        terminated = true;
        Object recordTo = spec.get("record_to");
        if (recordTo instanceof String) {
            try {
                Files.write(Paths.get((String) recordTo), Json.write(map("target", spec.get("target"), "calls", recording)).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                e.printStackTrace(log);
            }
        }
        int code = 0;
        if (process != null) {
            try {
                process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                code = process.isAlive() ? 0 : process.exitValue();
            } catch (InterruptedException ignored) {
                // exiting anyway
            }
        }
        event("exited", map("exitCode", code));
        event("terminated", null);
    }

    void shutdown() {
        terminated = true;
        try {
            if (vm != null) vm.exit(1);
        } catch (Exception ignored) {
            // already gone
        }
        if (process != null) process.destroyForcibly();
    }

    void onMethodExit(MethodExitEvent e) {
        if (e.request() == landing) {
            erm.deleteEventRequest(landing);
            landing = null;
            createStep(e.thread(), StepRequest.STEP_INTO);
            return;
        }
        int frameCount;
        try {
            frameCount = e.thread().frameCount();
        } catch (IncompatibleThreadStateException ex) {
            return;
        }
        for (PendingExit pending : new ArrayList<PendingExit>(pendingExits)) {
            if (pending.thread.equals(e.thread()) && pending.method.equals(e.method()) && pending.frameCount == frameCount) {
                pendingExits.remove(pending);
                erm.deleteEventRequest(pending.request);
                Object response = toJson(e.thread(), e.returnValue());
                pending.call.put("response", response);
                appendLog(pending.call);
                if ("record".equals(pending.call.get("mode"))) recording.add(map("target", pending.call.get("target"), "response", response));
                return;
            }
        }
        if (e.request() == returnWatch && !e.method().isConstructor() && !e.method().isStaticInitializer()
                && !boundaries.containsKey(e.method().declaringType().name().replace('$', '.') + "." + e.method().name())) {
            Value v = e.returnValue();
            if (v == null || v.type() == null || !"void".equals(e.method().returnTypeName())) {
                String rendered = new Renderer(e.thread()).render(v, 1);
                returns.add(new String[] {String.valueOf(frameCount), frameName(e.location()), rendered});
                if (returns.size() > 20) returns.remove(0);
            }
        }
    }

    // ------------------------------------------------------------ boundaries

    /** Handles a call that reached a boundary. True when it was intercepted (the real code won't run). */
    @SuppressWarnings("unchecked")
    boolean onBoundary(BreakpointEvent bp, String target, boolean stepping) {
        ThreadReference thread = bp.thread();
        Renderer r = new Renderer(thread);
        List<EventRequest> paused = pauseRequests();
        try {
            StackFrame frame = thread.frame(0);
            Method method = bp.location().method();
            List<Value> argValues;
            ObjectReference proxied = null;
            if (target.isEmpty()) {
                // A call on a wired interface: Boundaries.call(target, method, args).
                List<Value> callArgs = frame.getArgumentValues();
                target = ((StringReference) callArgs.get(0)).value();
                proxied = (ObjectReference) callArgs.get(1);
                argValues = callArgs.get(2) == null ? new ArrayList<Value>() : ((ArrayReference) callArgs.get(2)).getValues();
            } else {
                argValues = frame.getArgumentValues();
            }
            Map<String, Object> config = boundaries.get(target);
            String mode = config == null ? "auto" : String.valueOf(config.get("mode") == null ? "stub" : config.get("mode"));
            List<Object> args = new ArrayList<Object>();
            for (Value v : argValues) args.add(toJson(thread, v));
            Map<String, Object> call = map("target", target, "mode", mode, "args", args, "kwargs", new LinkedHashMap<String, Object>());

            if ("auto".equals(mode)) {
                call.put("response", null);
                call.put("note", "no implementation was wired in, so the call did nothing");
                appendLog(call);
                return false;
            }
            if (("record".equals(mode) || "live".equals(mode))) {
                if (proxied != null) {
                    call.put("mode", "auto");
                    call.put("response", null);
                    call.put("note", "no real implementation is wired in to call");
                    appendLog(call);
                    return false;
                }
                MethodExitRequest exit = erm.createMethodExitRequest();
                exit.addThreadFilter(thread);
                exit.addClassFilter(method.declaringType());
                exit.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                exit.enable();
                pendingExits.add(new PendingExit(thread, thread.frameCount(), method, call, exit));
                return false;
            }
            Object response = config.get("response");
            Object raises = config.get("raises");
            if ("replay".equals(mode)) {
                List<Map<String, Object>> queue = replay.get(target);
                if (queue == null || queue.isEmpty()) {
                    raises = "IllegalStateException: codewalk: the recording has no more responses for " + target;
                } else {
                    Map<String, Object> entry = queue.remove(0);
                    response = entry.get("response");
                    raises = entry.get("raised");
                }
            }
            if (raises != null) {
                String spec = raises instanceof Map ? ((Map<String, Object>) raises).get("type") + ": " + ((Map<String, Object>) raises).get("message") : String.valueOf(raises);
                call.put("raised", spec);
                appendLog(call);
                Value exc = proxied != null
                        ? r.invokeStatic(BOUNDARY_CLASS, "exceptionFor", "(Ljava/lang/String;Ljava/lang/reflect/Method;)Ljava/lang/Throwable;",
                                vm.mirrorOf(spec), proxied)
                        : r.invokeStatic(BOUNDARY_CLASS, "exceptionForMethod",
                                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Throwable;",
                                vm.mirrorOf(spec), vm.mirrorOf(method.declaringType().name()), vm.mirrorOf(method.name()),
                                vm.mirrorOf(paramTypes(method)));
                if (exc instanceof ObjectReference) thread.stop((ObjectReference) exc);
                if (stepping) stepAfterExit(thread, method);
                return true;
            }
            call.put("response", response);
            appendLog(call);
            Value value;
            String json = Json.write(response);
            if (proxied != null) {
                value = r.invokeStatic(BOUNDARY_CLASS, "stubValueFor", "(Ljava/lang/String;Ljava/lang/reflect/Method;)Ljava/lang/Object;",
                        vm.mirrorOf(json), proxied);
            } else {
                value = returnValue(r, method, response, json);
            }
            thread.forceEarlyReturn(value);
            if (stepping) stepAfterExit(thread, method);
            return true;
        } catch (Exception ex) {
            ex.printStackTrace(log);
            event("output", map("category", "stderr", "output", "codewalk: could not intercept " + target + ": " + ex + "\n"));
            return false;
        } finally {
            resumeRequests(paused);
        }
    }

    private MethodExitRequest landing;

    /**
     * A step that landed on an intercepted call resumes once the call has returned.
     * (A step created at the entry of a method that is forced to return gets lost in JDWP.)
     */
    void stepAfterExit(ThreadReference thread, Method method) {
        landing = erm.createMethodExitRequest();
        landing.addThreadFilter(thread);
        landing.addClassFilter(method.declaringType());
        landing.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        landing.enable();
    }

    Value returnValue(Renderer r, Method method, Object response, String json) throws Exception {
        String type = method.returnTypeName();
        switch (type) {
            case "void": return vm.mirrorOfVoid();
            case "boolean": return vm.mirrorOf(Boolean.TRUE.equals(response));
            case "int": return vm.mirrorOf(number(response).intValue());
            case "long": return vm.mirrorOf(number(response).longValue());
            case "double": return vm.mirrorOf(number(response).doubleValue());
            case "float": return vm.mirrorOf(number(response).floatValue());
            case "short": return vm.mirrorOf(number(response).shortValue());
            case "byte": return vm.mirrorOf(number(response).byteValue());
            case "char": return vm.mirrorOf(response == null ? '\0' : response.toString().charAt(0));
            case "java.lang.String":
                if (response == null || response instanceof String) return response == null ? null : vm.mirrorOf((String) response);
                // fall through: let the binder write it
            default:
                return r.invokeStatic(BOUNDARY_CLASS, "stubValue",
                        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;",
                        vm.mirrorOf(json), vm.mirrorOf(method.declaringType().name()), vm.mirrorOf(method.name()), vm.mirrorOf(paramTypes(method)));
        }
    }

    static String paramTypes(Method method) {
        StringBuilder params = new StringBuilder();
        for (String p : method.argumentTypeNames()) {
            if (params.length() > 0) params.append(',');
            params.append(p);
        }
        return params.toString();
    }

    static BigDecimal number(Object v) {
        if (v == null) return BigDecimal.ZERO;
        return v instanceof BigDecimal ? (BigDecimal) v : new BigDecimal(v.toString());
    }

    /** Requests that must not fire while we call into the debugged JVM. */
    List<EventRequest> pauseRequests() {
        List<EventRequest> paused = new ArrayList<EventRequest>();
        List<EventRequest> all = new ArrayList<EventRequest>();
        all.addAll(erm.stepRequests());
        all.addAll(erm.exceptionRequests());
        all.addAll(erm.methodExitRequests());
        all.addAll(erm.breakpointRequests());
        // Class loading during the call would otherwise suspend the thread we are waiting on.
        all.addAll(erm.classPrepareRequests());
        for (EventRequest req : all) {
            if (req.isEnabled()) {
                req.disable();
                paused.add(req);
            }
        }
        return paused;
    }

    static void resumeRequests(List<EventRequest> paused) {
        for (EventRequest req : paused) {
            try {
                req.enable();
            } catch (Exception ignored) {
                // deleted meanwhile
            }
        }
    }

    void appendLog(Map<String, Object> call) {
        Object path = spec.get("boundary_log");
        if (!(path instanceof String)) return;
        call.put("ts", System.currentTimeMillis() / 1000.0);
        try {
            Files.write(Paths.get((String) path), (Json.write(call) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND, StandardOpenOption.CREATE);
        } catch (IOException e) {
            e.printStackTrace(log);
        }
    }

    Object toJson(ThreadReference thread, Value v) {
        if (v == null) return null;
        if (v instanceof StringReference) return ((StringReference) v).value();
        if (v instanceof BooleanValue) return ((BooleanValue) v).value();
        if (v instanceof CharValue) return String.valueOf(((CharValue) v).value());
        if (v instanceof PrimitiveValue) return Json.parse(v.toString());
        Value json = new Renderer(thread).invokeStatic("dev.codewalk.runner.Json", "writeSafely", "(Ljava/lang/Object;)Ljava/lang/String;", v);
        if (json instanceof StringReference) {
            try {
                return Json.parse(((StringReference) json).value());
            } catch (Exception ignored) {
                return ((StringReference) json).value();
            }
        }
        return v.toString();
    }

    // ------------------------------------------------------------- rendering

    /** Turns values into the short strings shown as locals: like a debugger's variables view. */
    final class Renderer {
        final ThreadReference thread;
        int budget = 40; // method calls per render, so a huge object can't stall a step

        Renderer(ThreadReference thread) {
            this.thread = thread;
        }

        Value invoke(ObjectReference obj, String name, String signature, Value... args) {
            if (budget-- <= 0) return null;
            List<EventRequest> paused = pauseRequests();
            try {
                Method m = ((ClassType) obj.referenceType()).concreteMethodByName(name, signature);
                if (m == null) return null;
                return obj.invokeMethod(thread, m, Arrays.asList(args), ObjectReference.INVOKE_SINGLE_THREADED);
            } catch (Exception e) {
                return null;
            } finally {
                resumeRequests(paused);
            }
        }

        Value invokeStatic(String className, String name, String signature, Value... args) {
            List<EventRequest> paused = pauseRequests();
            try {
                List<ReferenceType> types = vm.classesByName(className);
                if (types.isEmpty()) return null;
                ClassType type = (ClassType) types.get(0);
                Method m = type.concreteMethodByName(name, signature);
                return type.invokeMethod(thread, m, Arrays.asList(args), ObjectReference.INVOKE_SINGLE_THREADED);
            } catch (com.sun.jdi.InvocationException e) {
                log.println("codewalk: " + className + "." + name + " threw " + e.exception().referenceType().name());
                return null;
            } catch (Exception e) {
                e.printStackTrace(log);
                return null;
            } finally {
                resumeRequests(paused);
            }
        }

        String render(Value v, int depth) {
            String s = renderInner(v, depth);
            return s.length() > 300 ? s.substring(0, 297) + "..." : s;
        }

        String renderInner(Value v, int depth) {
            if (v == null) return "null";
            if (v instanceof StringReference) return Json.quote(((StringReference) v).value());
            if (v instanceof CharValue) return "'" + ((CharValue) v).value() + "'";
            if (v instanceof PrimitiveValue) return v.toString();
            if (v instanceof ArrayReference) {
                ArrayReference arr = (ArrayReference) v;
                int n = arr.length();
                return "[" + items(arr.getValues(0, Math.min(n, 10)), n, depth) + "]";
            }
            ObjectReference obj = (ObjectReference) v;
            String type = obj.referenceType().name();
            if (depth >= 3) return shortType(type) + "@" + obj.uniqueID();
            if (isA(obj, "java.util.Collection")) {
                Value arr = invoke(obj, "toArray", "()[Ljava/lang/Object;");
                if (arr instanceof ArrayReference) {
                    ArrayReference a = (ArrayReference) arr;
                    return "[" + items(a.getValues(0, Math.min(a.length(), 10)), a.length(), depth) + "]";
                }
            }
            if (overridesToString(obj) && !type.startsWith("dev.codewalk.")) {
                Value s = invoke(obj, "toString", "()Ljava/lang/String;");
                if (s instanceof StringReference) return ((StringReference) s).value();
            }
            if (type.startsWith("java.") || type.startsWith("jdk.") || type.contains("$Proxy") || type.startsWith("com.sun.proxy")) {
                Value s = invoke(obj, "toString", "()Ljava/lang/String;");
                return s instanceof StringReference ? ((StringReference) s).value() : shortType(type);
            }
            StringBuilder sb = new StringBuilder(shortType(type)).append('{');
            boolean first = true;
            for (Field f : obj.referenceType().allFields()) {
                if (f.isStatic() || f.isSynthetic()) continue;
                if (!first) sb.append(", ");
                first = false;
                sb.append(f.name()).append('=').append(render(obj.getValue(f), depth + 1));
                if (sb.length() > 300) break;
            }
            return sb.append('}').toString();
        }

        String items(List<Value> values, int total, int depth) {
            StringBuilder sb = new StringBuilder();
            for (Value item : values) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(render(item, depth + 1));
            }
            if (total > values.size()) sb.append(", … ").append(total - values.size()).append(" more");
            return sb.toString();
        }

        boolean overridesToString(ObjectReference obj) {
            if (!(obj.referenceType() instanceof ClassType)) return false;
            Method m = ((ClassType) obj.referenceType()).concreteMethodByName("toString", "()Ljava/lang/String;");
            return m != null && !m.declaringType().name().equals("java.lang.Object");
        }

        boolean isA(ObjectReference obj, String iface) {
            if (!(obj.referenceType() instanceof ClassType)) return false;
            for (com.sun.jdi.InterfaceType i : ((ClassType) obj.referenceType()).allInterfaces()) {
                if (i.name().equals(iface)) return true;
            }
            return false;
        }
    }

    static String shortType(String name) {
        String n = name.substring(name.lastIndexOf('.') + 1);
        return n.replace('$', '.');
    }
}
