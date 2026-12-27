import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.tools.*;

/** Syntax-only discovery without fixture execution or replay-factory interpretation. */
public final class SourceInventory {
  private final CompilationUnitTree unit;
  private final Trees trees;
  private final String source;
  private final String path;
  private final List<Map<String, Object>> classes = new ArrayList<>();
  private final Deque<Map<String, Object>> owners = new ArrayDeque<>();

  private SourceInventory(CompilationUnitTree unit, Trees trees, Path root) throws IOException {
    this.unit = unit;
    this.trees = trees;
    Path file = Paths.get(unit.getSourceFile().toUri());
    this.path = root.relativize(file.toAbsolutePath()).toString();
    this.source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
  }

  private long position(Tree tree) {
    return trees.getSourcePositions().getStartPosition(unit, tree);
  }

  private long line(Tree tree) {
    long position = position(tree);
    return position < 0 ? -1 : unit.getLineMap().getLineNumber(position);
  }

  private String text(Tree tree) {
    if (tree == null) return "";
    long start = position(tree), end = trees.getSourcePositions().getEndPosition(unit, tree);
    return start < 0 || end < start ? tree.toString() : source.substring((int) start, (int) end);
  }

  private List<String> annotations(ModifiersTree modifiers) {
    List<String> result = new ArrayList<>();
    for (AnnotationTree annotation : modifiers.getAnnotations()) result.add(text(annotation));
    return result;
  }

  @SuppressWarnings("unchecked")
  private void scan() {
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitClass(ClassTree tree, Void ignored) {
        String simple = tree.getSimpleName().toString();
        if (simple.isEmpty()) simple = "anonymous@" + line(tree);
        String name = owners.isEmpty()
            ? (unit.getPackageName() == null ? "" : unit.getPackageName() + ".") + simple
            : owners.peek().get("name") + "$" + simple;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name); row.put("path", path); row.put("line", line(tree));
        row.put("source_start", position(tree));
        row.put("source_end", trees.getSourcePositions().getEndPosition(unit, tree));
        row.put("kind", tree.getKind().name()); row.put("annotations", annotations(tree.getModifiers()));
        row.put("modifiers", tree.getModifiers().getFlags().toString());
        row.put("extends", text(tree.getExtendsClause()));
        row.put("implements", tree.getImplementsClause().toString());
        row.put("fields", new ArrayList<Map<String, Object>>());
        row.put("methods", new ArrayList<Map<String, Object>>());
        row.put("initializers", new ArrayList<String>());
        classes.add(row); owners.push(row);
        for (Tree member : tree.getMembers()) {
          if (member instanceof VariableTree) {
            VariableTree field = (VariableTree) member;
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("name", field.getName().toString()); info.put("type", text(field.getType()));
            info.put("line", line(field)); info.put("annotations", annotations(field.getModifiers()));
            info.put("modifiers", field.getModifiers().getFlags().toString());
            info.put("initializer", text(field.getInitializer()));
            ((List<Map<String, Object>>) row.get("fields")).add(info);
          } else if (member instanceof BlockTree) {
            ((List<String>) row.get("initializers")).add(text(member));
          }
        }
        super.visitClass(tree, ignored); owners.pop();
        return null;
      }

      @Override
      public Void visitMethod(MethodTree tree, Void ignored) {
        if (owners.isEmpty()) return null;
        Map<String, Object> method = new LinkedHashMap<>();
        method.put("name", tree.getName().toString()); method.put("line", line(tree));
        method.put("source_start", position(tree));
        method.put("source_end", trees.getSourcePositions().getEndPosition(unit, tree));
        method.put("annotations", annotations(tree.getModifiers()));
        method.put("parameters", tree.getParameters().toString());
        method.put("return_type", text(tree.getReturnType()));
        method.put("modifiers", tree.getModifiers().getFlags().toString());
        method.put("body", text(tree.getBody()));
        List<Map<String, Object>> calls = new ArrayList<>();
        method.put("calls", calls);
        new TreeScanner<Void, Void>() {
          @Override
          public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("select", call.getMethodSelect().toString());
            info.put("arguments", call.getArguments().toString());
            info.put("line", line(call)); calls.add(info);
            return super.visitMethodInvocation(call, unused);
          }
          @Override
          public Void visitNewClass(NewClassTree call, Void unused) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("select", "new " + call.getIdentifier());
            info.put("arguments", call.getArguments().toString());
            info.put("line", line(call)); calls.add(info);
            return super.visitNewClass(call, unused);
          }
        }.scan(tree.getBody(), null);
        ((List<Map<String, Object>>) owners.peek().get("methods")).add(method);
        return super.visitMethod(tree, ignored);
      }
    }.scan(unit, null);
  }

  public static String json(Object value) {
    if (value == null) return "null";
    if (value instanceof Number || value instanceof Boolean) return value.toString();
    if (value instanceof Map) {
      List<String> fields = new ArrayList<>();
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet())
        fields.add(json(entry.getKey().toString()) + ":" + json(entry.getValue()));
      return "{" + String.join(",", fields) + "}";
    }
    if (value instanceof Iterable) {
      List<String> entries = new ArrayList<>();
      for (Object item : (Iterable<?>) value) entries.add(json(item));
      return "[" + String.join(",", entries) + "]";
    }
    StringBuilder output = new StringBuilder("\"");
    for (char c : value.toString().toCharArray()) {
      if (c == '"' || c == '\\') output.append('\\').append(c);
      else if (c == '\n') output.append("\\n");
      else if (c == '\r') output.append("\\r");
      else if (c == '\t') output.append("\\t");
      else if (c < 32) output.append(String.format("\\u%04x", (int) c));
      else output.append(c);
    }
    return output.append('"').toString();
  }

  public static void main(String[] arguments) throws Exception {
    Path root = Paths.get(arguments[0]).toAbsolutePath();
    List<String> files = Files.readAllLines(Paths.get(arguments[1]), StandardCharsets.UTF_8);
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
         PrintWriter output = new PrintWriter(arguments[2], "UTF-8");
         PrintWriter errors = new PrintWriter(arguments[3], "UTF-8")) {
      JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics,
          Arrays.asList("-proc:none", "-Xlint:none"), null, manager.getJavaFileObjectsFromStrings(files));
      Trees trees = Trees.instance(task);
      for (CompilationUnitTree unit : task.parse()) {
        SourceInventory inventory = new SourceInventory(unit, trees, root);
        inventory.scan();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("path", inventory.path);
        row.put("source_sha256", sha256(inventory.source.getBytes(StandardCharsets.UTF_8)));
        row.put("imports", unit.getImports().toString());
        row.put("classes", inventory.classes);
        output.println(json(row));
      }
      for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("path", diagnostic.getSource() == null ? null : diagnostic.getSource().getName());
        error.put("line", diagnostic.getLineNumber()); error.put("kind", diagnostic.getKind().name());
        error.put("message", diagnostic.getMessage(Locale.ROOT)); errors.println(json(error));
      }
    }
  }

  public static String sha256(byte[] bytes) throws Exception {
    StringBuilder result = new StringBuilder();
    for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
      result.append(String.format("%02x", value & 255));
    return result.toString();
  }
}
