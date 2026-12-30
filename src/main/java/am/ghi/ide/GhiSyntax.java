package am.ghi.ide;

import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiFile;
import com.intellij.psi.TokenType;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Immutable file syntax shared across project snapshots. Never cache resolved imports here. */
record GhiSyntax(List<GhiSymbols.Token> tokens, List<Block> blocks) {
    // Block zero is the implicit file scope. Other IDs are one-based in source order.
    record Block(int start, int end, int parent) {}

    static GhiSyntax of(PsiFile file) {
        return CachedValuesManager.getCachedValue(file, () ->
            CachedValueProvider.Result.create(read(file), file));
    }

    private static GhiSyntax read(PsiFile file) {
        var tokens = new ArrayList<GhiSymbols.Token>();
        var blocks = new ArrayList<Block>();
        var parents = new ArrayDeque<Integer>();
        parents.push(0);
        ASTNode root = file.getNode();
        ASTNode node = root;
        int offset = 0;
        while (true) {
            if (node.getElementType() == GhiParser.BLOCK) {
                // An unfinished block also owns trailing whitespace up to the caret.
                var last = node.getLastChildNode();
                int end = last != null && last.getElementType() == GhiLexer.RBRACE
                    ? offset + node.getTextLength() : file.getTextLength() + 1;
                blocks.add(new Block(offset, end, parents.peek()));
                parents.push(blocks.size());
            }
            if (node.getFirstChildNode() != null) {
                node = node.getFirstChildNode();
                continue;
            }
            var kind = node.getElementType();
            int end = offset + node.getTextLength();
            if (kind != TokenType.WHITE_SPACE && kind != GhiLexer.COMMENT && end > offset)
                tokens.add(new GhiSymbols.Token(node.getText(), offset, end, kind == GhiLexer.IDENTIFIER));
            offset = end;
            while (node != root) {
                if (node.getElementType() == GhiParser.BLOCK) parents.pop();
                if (node.getTreeNext() != null) break;
                node = node.getTreeParent();
            }
            if (node == root) break;
            node = node.getTreeNext();
        }
        return new GhiSyntax(List.copyOf(tokens), List.copyOf(blocks));
    }
}
