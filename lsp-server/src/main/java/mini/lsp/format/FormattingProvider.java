package mini.lsp.format;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import mini.lsp.workspace.Analysis;
import org.eclipse.jdt.core.ToolFactory;
import org.eclipse.jdt.core.formatter.CodeFormatter;
import org.eclipse.jdt.core.formatter.DefaultCodeFormatterConstants;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.text.edits.ReplaceEdit;

/**
 * Document formatting on top of the JDT formatter. The formatter is shipped
 * with the ECJ jar already used for diagnostics, so formatting stays offline
 * and consistent with the compiler's view of the language.
 */
public final class FormattingProvider {

    private FormattingProvider() {
    }

    public static List<TextEdit> format(Analysis current, int tabSize, boolean insertSpaces) {
        String text = current.text();
        if (text == null || text.isBlank()) return List.of();

        Map<String, String> options = new HashMap<>();
        options.put(DefaultCodeFormatterConstants.FORMATTER_TAB_CHAR,
                insertSpaces ? "space" : "tab");
        int size = tabSize > 0 ? tabSize : 4;
        options.put(DefaultCodeFormatterConstants.FORMATTER_TAB_SIZE, Integer.toString(size));
        options.put(DefaultCodeFormatterConstants.FORMATTER_INDENTATION_SIZE, Integer.toString(size));

        CodeFormatter formatter = ToolFactory.createCodeFormatter(options);
        int kind = CodeFormatter.K_COMPILATION_UNIT | CodeFormatter.F_INCLUDE_COMMENTS;
        org.eclipse.text.edits.TextEdit edit = formatter.format(
                kind, text, 0, text.length(), 0, lineSeparator(text));
        if (edit == null) return List.of();

        List<TextEdit> edits = new ArrayList<>();
        collect(edit, text, edits);
        return edits;
    }

    private static void collect(org.eclipse.text.edits.TextEdit edit, String text,
                                List<TextEdit> out) {
        org.eclipse.text.edits.TextEdit[] children = edit.getChildren();
        if (children != null && children.length > 0) {
            for (org.eclipse.text.edits.TextEdit child : children) collect(child, text, out);
            return;
        }
        String replacement = edit instanceof ReplaceEdit replace && replace.getText() != null
                ? replace.getText() : "";
        if (edit.getLength() == 0 && replacement.isEmpty()) return;
        out.add(new TextEdit(range(text, edit.getOffset(), edit.getOffset() + edit.getLength()),
                replacement));
    }

    private static Range range(String text, int start, int end) {
        return new Range(position(text, start), position(text, end));
    }

    private static Position position(String text, int offset) {
        int limit = Math.min(Math.max(offset, 0), text.length());
        int line = 0;
        int lineStart = 0;
        for (int i = 0; i < limit; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return new Position(line, limit - lineStart);
    }

    private static String lineSeparator(String text) {
        return text.contains("\r\n") ? "\r\n" : "\n";
    }
}
