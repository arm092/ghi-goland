package am.ghi.ide;

import com.intellij.lang.*;
import com.intellij.psi.tree.IElementType;
import java.util.*;
import static am.ghi.ide.GhiLexer.*;

/** Error-tolerant PSI. Each group owns its current declaration or control statement. */
final class GhiParser implements PsiParser {
    static final IElementType BLOCK=node("BLOCK"), PARENS=node("PARENS"), BRACKETS=node("BRACKETS");
    static final IElementType NAMESPACE=node("NAMESPACE"), IMPORT=node("IMPORT"), TYPE=node("TYPE_DECL"),
        FUNCTION=node("FUNCTION_DECL"), VARIABLE=node("VARIABLE_DECL"), RETURN=node("RETURN"),
        LOOP=node("LOOP"), IF=node("IF"), SWITCH=node("SWITCH"), SELECT=node("SELECT"),
        EXCEPTION=node("EXCEPTION"), TRANSFER=node("TRANSFER");
    private static IElementType node(String name){return new IElementType(name,GhiLanguage.INSTANCE);}
    private static IElementType statement(String word){
        return switch(word){
            case "namespace" -> NAMESPACE;
            case "import" -> IMPORT;
            case "type","class","interface","enum" -> TYPE;
            case "func","constructor" -> FUNCTION;
            case "var","const" -> VARIABLE;
            case "return" -> RETURN;
            case "for" -> LOOP;
            case "if" -> IF;
            case "select" -> SELECT;
            case "switch" -> SWITCH;
            case "try","catch","finally" -> EXCEPTION;
            case "go","defer","throw","break","continue","goto","fallthrough" -> TRANSFER;
            default -> null;
        };
    }
    private static final class Group {
        final PsiBuilder.Marker marker;
        final IElementType kind,close;
        PsiBuilder.Marker pending;
        IElementType current;
        boolean body;
        Group(PsiBuilder.Marker marker,IElementType kind,IElementType close){
            this.marker=marker;this.kind=kind;this.close=close;
        }
        void finishStatement(){
            if(pending!=null)pending.done(current);
            pending=null;current=null;body=false;
        }
        void finish(){finishStatement();marker.done(kind);}
        boolean header(){return !body&&(current==LOOP||current==IF||current==SWITCH);}
    }
    private static boolean shortDeclaration(CharSequence text,int offset){
        while(offset<text.length()&&(text.charAt(offset)==' '||text.charAt(offset)=='\t'))offset++;
        return offset+1<text.length()&&text.charAt(offset)==':'&&text.charAt(offset+1)=='=';
    }
    @Override public ASTNode parse(IElementType root,PsiBuilder builder){
        var groups=new ArrayDeque<Group>();
        groups.push(new Group(builder.mark(),root,null));
        CharSequence text=builder.getOriginalText();
        int end=0;
        boolean terminator=false;
        String previous="";
        while(!builder.eof()){
            var token=builder.getTokenType();
            String word=builder.getTokenText();
            int start=builder.getCurrentOffset();
            boolean newline=false;
            for(int i=end;i<start;i++)if(text.charAt(i)=='\n'){newline=true;break;}
            if(token==RBRACE)
                while(groups.size()>1&&groups.peek().close!=RBRACE)groups.pop().finish();
            var group=groups.peek();
            if(group.close==token||terminator&&newline||word.equals(";")&&!group.header()
                    ||group.body&&Set.of("catch","finally").contains(word))group.finishStatement();
            if(group.pending==null&&(group.kind==BLOCK||group.kind==root)){
                var kind=statement(word);
                if(kind==null&&token==IDENTIFIER&&builder.lookAhead(1)==OPERATOR&&builder.lookAhead(2)==OPERATOR
                    &&shortDeclaration(text,start+word.length()))kind=VARIABLE;
                if(kind!=null){group.current=kind;group.pending=builder.mark();}
            }
            if(token==LBRACE)groups.push(new Group(builder.mark(),BLOCK,RBRACE));
            if(token==LPAREN)groups.push(new Group(builder.mark(),PARENS,RPAREN));
            if(token==LBRACKET)groups.push(new Group(builder.mark(),BRACKETS,RBRACKET));
            boolean contextualName=word.equals("map")&&Set.of("func",".","?.").contains(previous);
            var name=token==IDENTIFIER||contextualName?builder.mark():null;
            previous=word;
            end=start+word.length();
            terminator=token==IDENTIFIER||token==NUMBER||token==STRING||token==RPAREN||token==RBRACKET||token==RBRACE
                ||Set.of("nil","true","false","return","break","continue","fallthrough","this","parent").contains(word);
            builder.advanceLexer();
            if(name!=null)name.done(GhiParserDefinition.NAME);
            if(group.close==token){
                groups.pop().finish();
                if(token==RBRACE)groups.peek().body=true;
            }
        }
        while(!groups.isEmpty())groups.pop().finish();
        return builder.getTreeBuilt();
    }
}
