package org.bbrun.parser;

import org.antlr.v4.runtime.atn.ATN;
import org.antlr.v4.runtime.atn.LexerATNSimulator;
import org.antlr.v4.runtime.atn.ParserATNSimulator;
import org.antlr.v4.runtime.atn.PredictionContextCache;
import org.antlr.v4.runtime.dfa.DFA;
import org.antlr.v4.runtime.dfa.DFAState;


/**
 * What ANTLR learns of the grammar from the texts it reads, shared by all: the next one is read
 * faster. It never forgets by itself, so texts unlike any before fill the memory of a process that
 * reads the scripts of others: past a size it starts again. One text alone may teach it without end,
 * fifteen thousand characters of calls inside calls of every kind: that one is refused.
 */
final class Learned {

    /** The scripts of a whole team, some three hundred of up to 40,000 characters, teach it 2,500 entries together. */
    private static final int MOST = 20_000;
    private static final int MOST_OF_ONE_TEXT = 5_000;
    private static volatile Learned now = new Learned();

    private final DFA[] lexer = states(BBRunLexer._ATN);
    private final DFA[] parser = states(BBRunParser._ATN);
    private final PredictionContextCache contexts = new PredictionContextCache();

    private static DFA[] states(ATN atn) {
        DFA[] all = new DFA[atn.getNumberOfDecisions()];
        for (int i = 0; i < all.length; i++) all[i] = new DFA(atn.getDecisionState(i), i);
        return all;
    }

    /** Makes a text's lexer and parser use what the texts before it taught, and add to it. */
    static void teach(BBRunLexer lexer, BBRunParser parser) {
        Learned all = now;
        if (all.size() > MOST) {
            forget();
            all = now;
        }
        lexer.setInterpreter(new LexerATNSimulator(lexer, BBRunLexer._ATN, all.lexer, all.contexts));
        parser.setInterpreter(new Reading(parser, all));
    }

    /** Reads one text: says when it teaches too much, and stops when its thread is stopped. */
    private static final class Reading extends ParserATNSimulator {
        private int taught;

        Reading(BBRunParser parser, Learned all) {
            super(parser, BBRunParser._ATN, all.parser, all.contexts);
        }

        @Override
        protected DFAState addDFAState(DFA dfa, DFAState state) {
            if (Thread.currentThread().isInterrupted()) throw new RuntimeException("Cancelled while the script was read");
            if (++taught > MOST_OF_ONE_TEXT) {
                forget();
                throw new RuntimeException("Script syntax errors:\n  too many expressions of different kinds inside each other:"
                        + " give some a name with let");
            }
            return super.addDFAState(dfa, state);
        }
    }

    /** Starts again: also after a text that broke off while it was learned from. */
    static void forget() {
        now = new Learned();
    }

    static int learned() {
        return now.size();
    }

    private int size() {
        int all = contexts.size();
        for (DFA dfa : lexer) all += dfa.states.size();
        for (DFA dfa : parser) all += dfa.states.size();
        return all;
    }
}
