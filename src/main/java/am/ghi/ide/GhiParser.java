package am.ghi.ide;

import com.intellij.lang.*;
import com.intellij.psi.tree.IElementType;
import java.util.ArrayDeque;
import static am.ghi.ide.GhiLexer.*;

/** Keep incomplete groups usable during editing. Diagnostics belong to the compiler. */
final class GhiParser implements PsiParser {
    static final IElementType BLOCK = node("BLOCK");
    static final IElementType PARENS = node("PARENS");
    static final IElementType BRACKETS = node("BRACKETS");
    private record Group(PsiBuilder.Marker marker, IElementType kind, IElementType close) {
        void finish() { marker.done(kind); }
    }
    private static IElementType node(String name) { return new IElementType(name, GhiLanguage.INSTANCE); }

    @Override public ASTNode parse(IElementType root, PsiBuilder builder) {
        var file = builder.mark();
        var groups = new ArrayDeque<Group>();
        while (!builder.eof()) {
            var token = builder.getTokenType();
            if (token == IDENTIFIER) {
                var name = builder.mark();
                builder.advanceLexer();
                name.done(GhiParserDefinition.NAME);
                continue;
            }
            if (token == LBRACE) groups.push(new Group(builder.mark(), BLOCK, RBRACE));
            if (token == LPAREN) groups.push(new Group(builder.mark(), PARENS, RPAREN));
            if (token == LBRACKET) groups.push(new Group(builder.mark(), BRACKETS, RBRACKET));
            // A missing parenthesis must not swallow the next function.
            if (token == RBRACE)
                while (!groups.isEmpty() && groups.peek().close != RBRACE) groups.pop().finish();
            builder.advanceLexer();
            if (!groups.isEmpty() && groups.peek().close == token) groups.pop().finish();
        }
        while (!groups.isEmpty()) groups.pop().finish();
        file.done(root);
        return builder.getTreeBuilt();
    }
}
