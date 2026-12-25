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

    /** What is wrong with a text: its first errors, each of a length to read. */
    private static void report(List<String> errors, String error) {
        if (errors.size() < 20) errors.add(error.length() > 1000 ? error.substring(0, 1000) + "…" : error);
        else if (errors.size() == 20) errors.add("… and more");
    }

    /** Reads a text; one nested deeper than the stack goes is refused as any other that cannot be read. */
    private static <T> T read(java.util.function.Supplier<T> reading) {
        try {
            return reading.get();
        } catch (StackOverflowError e) {
            Learned.forget();
            throw new RuntimeException("Script syntax errors:\n  nested too deep: too many brackets, blocks or operators inside each other");
        } catch (OutOfMemoryError e) {
            Learned.forget();
            throw e;
        }
    }

    /** One expression, as {@code ${...}} holds it inside a string. */
    public static org.bbrun.ast.ExpressionNode parseExpression(String text) {
        return read(() -> expression(text));
    }

    private static org.bbrun.ast.ExpressionNode expression(String text) {
        BBRunLexer lexer = new BBRunLexer(CharStreams.fromString(text));
        BBRunParser parser = new BBRunParser(new CommonTokenStream(lexer));
        Learned.teach(lexer, parser);
        List<String> errors = new ArrayList<>();
        BaseErrorListener errorListener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine, String msg, RecognitionException e) {
                report(errors, msg + reservedWordHint(recognizer, offendingSymbol));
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
        if (offendingSymbol instanceof Token t && "?".equals(t.getText()))
            return " (there is no a ? b : c: write if/else)";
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

    /**
     * A string whose {@code ${} is never closed is an error: {@code "${env("X")}"} ends the string
     * at the inner quote, and the script would otherwise go on with a wrong value and a stray name.
     */
    static List<String> unclosedInterpolations(CommonTokenStream tokens) {
        tokens.fill();
        List<String> errors = new ArrayList<>();
        for (Token token : tokens.getTokens()) {
            if (token.getType() != BBRunLexer.STRING) continue;
            String raw = token.getText();
            String text = AstBuilder.unescape(raw.substring(1, raw.length() - 1));
            int from = 0;
            int open;
            while ((open = text.indexOf("${", from)) >= 0) {
                if (open > 0 && text.charAt(open - 1) == '\\') {
                    from = open + 2;
                    continue;
                }
                int close = closingBrace(text, open + 2);
                if (close < 0) {
                    report(errors, "Line " + token.getLine() + ":" + token.getCharPositionInLine() + " the ${ of " + (raw.length() > 200 ? raw.substring(0, 200) + "…" : raw)
                            + " is not closed: inside \"...\" write the expression's strings in single quotes"
                            + " (\"${env('NAME')}\"), or write \\${ for the text ${");
                    break;
                }
                from = close + 1;
            }
        }
        return errors;
    }

    /** The index of the brace that closes the one before {@code from}, skipping string literals; -1 when none does. */
    public static int closingBrace(String text, int from) {
        int depth = 1;
        char quote = 0;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    public static ScriptNode parse(String scriptContent) {
        return read(() -> script(scriptContent));
    }

    private static ScriptNode script(String scriptContent) {
        CharStream stream = CharStreams.fromString(scriptContent);
        BBRunLexer lexer = new BBRunLexer(stream);
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        BBRunParser parser = new BBRunParser(tokens);
        Learned.teach(lexer, parser);

        List<String> errors = new ArrayList<>();
        BaseErrorListener errorListener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine, String msg, RecognitionException e) {
                report(errors, "Line " + line + ":" + charPositionInLine + " " + msg + reservedWordHint(recognizer, offendingSymbol));
            }
        };

        lexer.removeErrorListeners();
        lexer.addErrorListener(errorListener);
        parser.removeErrorListeners();
        parser.addErrorListener(errorListener);

        BBRunParser.ScriptContext tree = parser.script();
        errors.addAll(unclosedInterpolations(tokens));

        if (!errors.isEmpty()) {
            throw new RuntimeException("Script syntax errors:\n  " + String.join("\n  ", errors));
        }

        AstBuilder builder = new AstBuilder();
        return builder.visitScript(tree);
    }
}
