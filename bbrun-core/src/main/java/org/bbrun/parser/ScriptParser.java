package org.bbrun.parser;

import org.bbrun.ast.Statements.ScriptNode;
import org.antlr.v4.runtime.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class ScriptParser {

    public static ScriptNode parse(Path scriptPath) throws IOException {
        String content = Files.readString(scriptPath);
        return parse(content);
    }

    /** One expression, as {@code ${...}} holds it inside a string. */
    public static org.bbrun.ast.ExpressionNode parseExpression(String text) {
        BBRunLexer lexer = new BBRunLexer(CharStreams.fromString(text));
        BBRunParser parser = new BBRunParser(new CommonTokenStream(lexer));
        List<String> errors = new ArrayList<>();
        BaseErrorListener errorListener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine, String msg, RecognitionException e) {
                errors.add(msg + reservedWordHint(recognizer, offendingSymbol));
            }
        };
        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);
        BBRunParser.StandaloneExpressionContext tree = parser.standaloneExpression();
        if (!errors.isEmpty()) {
            throw new RuntimeException("${" + text + "}: " + String.join("; ", errors));
        }
        return (org.bbrun.ast.ExpressionNode) new AstBuilder().visit(tree.expression());
    }

    /**
     * When the error is at a reserved word written where a name goes ({@code let in = 1},
     * {@code for get in list}, {@code to = 2}), says so: ANTLR alone reports
     * "no viable alternative at input 'forget'".
     */
    static String reservedWordHint(Recognizer<?, ?> recognizer, Object offendingSymbol) {
        if (!(offendingSymbol instanceof Token token) || !(recognizer instanceof Parser parser)) return "";
        String literal = parser.getVocabulary().getLiteralName(token.getType());
        if (literal == null || !literal.matches("'[a-z]+'")) return "";
        TokenStream tokens = parser.getInputStream();
        if (tokens instanceof BufferedTokenStream buffered) buffered.fill();
        int index = token.getTokenIndex();
        String before = index > 0 ? tokens.get(index - 1).getText() : "";
        boolean namePosition = List.of("let", "for", "function").contains(before)
                || index + 1 < tokens.size() && "=".equals(tokens.get(index + 1).getText());
        return namePosition ? " (" + literal + " is a reserved word: it cannot name a variable, a loop variable or a function)" : "";
    }

    public static ScriptNode parse(String scriptContent) {
        CharStream stream = CharStreams.fromString(scriptContent);
        BBRunLexer lexer = new BBRunLexer(stream);
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        BBRunParser parser = new BBRunParser(tokens);

        List<String> errors = new ArrayList<>();
        BaseErrorListener errorListener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine, String msg, RecognitionException e) {
                errors.add("Line " + line + ":" + charPositionInLine + " " + msg + reservedWordHint(recognizer, offendingSymbol));
            }
        };

        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);

        BBRunParser.ScriptContext tree = parser.script();

        if (!errors.isEmpty()) {
            throw new RuntimeException("Script syntax errors:\n  " + String.join("\n  ", errors));
        }

        AstBuilder builder = new AstBuilder();
        return builder.visitScript(tree);
    }
}
