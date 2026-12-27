import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.io.*;
import org.jetbrains.kotlin.cli.jvm.compiler.*;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.psi.*;

/** Kotlin syntax discovery without fixture or workflow execution. */
public final class KotlinSourceInventory {
  private static int line(String source, int offset) {
    int result = 1;
    for (int i = 0; i < offset; i++) if (source.charAt(i) == '\n') result++;
    return result;
  }
  private static List<String> annotations(KtModifierListOwner owner) {
    List<String> result = new ArrayList<>();
    for (KtAnnotationEntry annotation : owner.getAnnotationEntries()) result.add(annotation.getText());
    return result;
  }
  public static void main(String[] args) throws Exception {
    Disposable disposable = Disposer.newDisposable();
    try (PrintWriter output = new PrintWriter(args[1], "UTF-8");
         PrintWriter diagnostics = new PrintWriter(args[2], "UTF-8")) {
      KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
          disposable, new CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES);
      KtPsiFactory factory = new KtPsiFactory(environment.getProject(), false);
      for (String name : Files.readAllLines(Paths.get(args[0]), StandardCharsets.UTF_8)) {
        String source = new String(Files.readAllBytes(Paths.get(name)), StandardCharsets.UTF_8);
        KtFile file = factory.createFile(Paths.get(name).getFileName().toString(), source);
        List<Map<String, Object>> classes = new ArrayList<>();
        Deque<Map<String, Object>> owners = new ArrayDeque<>();
        file.accept(new KtTreeVisitorVoid() {
          @Override
          @SuppressWarnings("unchecked")
          public void visitClassOrObject(KtClassOrObject declaration) {
            Map<String, Object> row = new LinkedHashMap<>();
            String simple = declaration.getName();
            if (simple == null) simple = "anonymous@" + line(source, declaration.getTextOffset());
            row.put("name", owners.isEmpty() ? file.getPackageFqName() + "." + simple
                : owners.peek().get("name") + "$" + simple);
            row.put("path", name); row.put("line", line(source, declaration.getTextOffset()));
            row.put("source_start", declaration.getTextRange().getStartOffset());
            row.put("source_end", declaration.getTextRange().getEndOffset());
            row.put("annotations", annotations(declaration));
            row.put("modifiers", declaration.getModifierList() == null ? "" : declaration.getModifierList().getText());
            row.put("kind", declaration instanceof KtClass && ((KtClass) declaration).isInterface() ? "INTERFACE" : "CLASS");
            List<String> bases = new ArrayList<>();
            for (KtSuperTypeListEntry base : declaration.getSuperTypeListEntries()) bases.add(base.getText());
            row.put("extends", String.join(",", bases));
            row.put("fields", new ArrayList<Map<String, Object>>());
            row.put("methods", new ArrayList<Map<String, Object>>());
            classes.add(row); owners.push(row);
            super.visitClassOrObject(declaration); owners.pop();
          }
          @Override
          @SuppressWarnings("unchecked")
          public void visitProperty(KtProperty declaration) {
            if (!owners.isEmpty()) {
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("name", declaration.getName());
              row.put("type", declaration.getTypeReference() == null ? "" : declaration.getTypeReference().getText());
              row.put("line", line(source, declaration.getTextOffset()));
              row.put("annotations", annotations(declaration));
              row.put("initializer", declaration.getInitializer() == null ? "" : declaration.getInitializer().getText());
              row.put("modifiers", declaration.isVar() ? "var" : "val");
              row.put("scope", declaration.getParent() instanceof KtClassBody ? "field" : "local");
              ((List<Map<String, Object>>) owners.peek().get("fields")).add(row);
            }
            super.visitProperty(declaration);
          }
          @Override
          @SuppressWarnings("unchecked")
          public void visitNamedFunction(KtNamedFunction declaration) {
            if (!owners.isEmpty()) {
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("name", declaration.getName()); row.put("line", line(source, declaration.getTextOffset()));
              row.put("source_start", declaration.getTextRange().getStartOffset());
              row.put("source_end", declaration.getTextRange().getEndOffset());
              row.put("annotations", annotations(declaration));
              row.put("parameters", declaration.getValueParameterList() == null ? "" : declaration.getValueParameterList().getText());
              row.put("body", declaration.getBodyExpression() == null ? "" : declaration.getBodyExpression().getText());
              List<Map<String, Object>> calls = new ArrayList<>(); row.put("calls", calls);
              if (declaration.getBodyExpression() != null) declaration.getBodyExpression().accept(new KtTreeVisitorVoid() {
                @Override
                public void visitCallExpression(KtCallExpression call) {
                  Map<String, Object> value = new LinkedHashMap<>();
                  String select = call.getCalleeExpression() == null ? "" : call.getCalleeExpression().getText();
                  if (call.getParent() instanceof KtDotQualifiedExpression) {
                    KtDotQualifiedExpression parent = (KtDotQualifiedExpression) call.getParent();
                    if (parent.getSelectorExpression() == call)
                      select = parent.getReceiverExpression().getText() + "." + select;
                  }
                  value.put("select", select);
                  value.put("arguments", call.getValueArgumentList() == null ? "" : call.getValueArgumentList().getText());
                  value.put("line", line(source, call.getTextOffset())); calls.add(value);
                  super.visitCallExpression(call);
                }
              });
              ((List<Map<String, Object>>) owners.peek().get("methods")).add(row);
            }
            super.visitNamedFunction(declaration);
          }
        });
        Map<String, Object> row = new LinkedHashMap<>();
        List<String> imports = new ArrayList<>();
        for (KtImportDirective entry : file.getImportDirectives()) imports.add(entry.getText());
        row.put("path", name); row.put("imports", String.join("\n", imports));
        row.put("source_sha256", SourceInventory.sha256(source.getBytes(StandardCharsets.UTF_8)));
        row.put("classes", classes); output.println(SourceInventory.json(row));
        for (PsiErrorElement error : PsiTreeUtil.collectElementsOfType(file, PsiErrorElement.class)) {
          Map<String, Object> info = new LinkedHashMap<>();
          info.put("path", name); info.put("line", line(source, error.getTextOffset()));
          info.put("message", error.getErrorDescription()); diagnostics.println(SourceInventory.json(info));
        }
      }
    } finally { Disposer.dispose(disposable); }
  }
}
