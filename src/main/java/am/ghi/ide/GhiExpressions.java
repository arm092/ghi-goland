package am.ghi.ide;

import java.util.*;
import am.ghi.ide.GhiSymbols.Token;

/** Token ranges are half-open. Missing operands produce UNKNOWN nodes during editing. */
final class GhiExpressions {
    enum Kind { NAME, LITERAL, TYPE, MEMBER, CALL, INDEX, SLICE, GROUP, UNARY, BINARY,
        CONDITIONAL, MATCH, ASSERTION, ARROW, UNKNOWN }
    record Expr(Kind kind,int start,int end,String op,List<Expr> parts) {
        Expr child(){return parts.getFirst();}
    }
    private final List<Token> tokens;
    private final String text;
    private final int[] pair;
    GhiExpressions(List<Token> tokens,String text){
        this.tokens=tokens;
        this.text=text;
        pair=new int[tokens.size()];
        Arrays.fill(pair,-1);
        var stack=new ArrayDeque<Integer>();
        for(int i=0;i<tokens.size();i++){
            String closer=switch(at(i)){case ")"->"(";case "]"->"[";case "}"->"{";default->"";};
            if(!closer.isEmpty()){
                while(!stack.isEmpty()&&!at(stack.peek()).equals(closer)){
                    if(at(stack.peek()).equals("{"))break;
                    stack.pop();
                }
                if(!stack.isEmpty()&&at(stack.peek()).equals(closer)){
                    int open=stack.pop();pair[open]=i;pair[i]=open;
                }
            }else if(Set.of("(","[","{").contains(at(i)))stack.push(i);
        }
    }
    String at(int i){return i<0||i>=tokens.size()?"":tokens.get(i).text();}
    int mate(int i){return i<0||i>=pair.length?-1:pair[i];}
    int next(int i){return mate(i)>i?mate(i)+1:i+1;}
    boolean endsLine(int i){
        if(i<=0||i>=tokens.size())return false;
        var t=tokens.get(i-1);
        if(!t.identifier()&&!Set.of(")","]","}","true","false","nil","this","parent","return","break","continue").contains(t.text())&&!literal(t.text()))return false;
        for(int p=t.end();p<tokens.get(i).start();p++)if(text.charAt(p)=='\n')return true;
        return false;
    }
    private boolean literal(String s){
        return !s.isEmpty()&&("\"'".indexOf(s.charAt(0))>=0||s.charAt(0)==96||Character.isDigit(s.charAt(0))||s.startsWith(".")&&s.length()>1);
    }
    int end(int start){
        int ternary=0;
        for(int i=start;i<tokens.size();i=next(i)){
            if(i>start&&endsLine(i)||Set.of(";","}",")","]","case","default").contains(at(i)))return i;
            if(at(i).equals("?"))ternary++;
            if(at(i).equals(":")&&ternary--==0)return i;
        }
        return tokens.size();
    }
    int find(int a,int b,String s){
        for(int i=a;i<b;i=next(i))if(at(i).equals(s))return i;
        return -1;
    }
    String typeText(int a,int b){
        var out=new StringBuilder();
        for(int i=a;i<b;i++){
            if(i>a&&at(i-1).equals("chan"))out.append(' ');
            out.append(at(i));
        }
        return out.toString();
    }
    int typeEnd(int a){
        int i=a;
        while(i<tokens.size()){
            if(Set.of("?","*","&","chan").contains(at(i))){i++;continue;}
            if(at(i).equals("<")&&at(i+1).equals("-")){i+=2;continue;}
            if(at(i).equals("map"))i++;
            if(at(i).equals("[")&&mate(i)>i){i=next(i);continue;}
            break;
        }
        if(i>=tokens.size()||!tokens.get(i).identifier())return a;
        i++;
        while(at(i).equals(".")&&i+1<tokens.size()&&tokens.get(i+1).identifier())i+=2;
        return at(i).equals("[")&&mate(i)>i?next(i):i;
    }
    String declaredType(int start){return typeText(start,typeEnd(start));}
    private static final List<Set<String>> LEVELS=List.of(Set.of("||"),Set.of("&&"),
        Set.of("==","!=","<",">","<=",">="),Set.of("+","-","|","^"),Set.of("*","/","%","<<",">>","&","&^"));
    private Expr node(Kind k,int a,int b,String op,Expr... parts){return new Expr(k,a,b,op,List.of(parts));}
    Expr parse(int a,int b){return parse(a,b,0);}
    private Expr parse(int a,int b,int depth){
        if(a<0||a>=b||b>tokens.size()||depth>80)return node(Kind.UNKNOWN,a,b,"");
        int d=depth+1;
        String first=at(a),last=at(b-1);
        if(b==a+1)return node(literal(first)||Set.of("nil","true","false").contains(first)?Kind.LITERAL:Kind.NAME,a,b,first);
        int op=-1,level=100,width=1,coalesce=-1;
        for(int i=a;i<b;i=next(i)){
            String s=at(i);
            if(i==a)continue;
            if(s.equals("??")&&coalesce<0)coalesce=i;
            if(s.equals("=>"))return node(Kind.ARROW,a,b,typeText(next(a),i));
            if(s.equals("?")){
                int nested=0;
                for(int k=i+1;k<b;k=next(k)){
                    if(at(k).equals("?"))nested++;
                    if(at(k).equals(":")&&nested--==0)
                        return node(Kind.CONDITIONAL,a,b,"?",parse(a,i,d),parse(i+1,k,d),parse(k+1,b,d));
                }
                return node(Kind.UNKNOWN,a,b,"");
            }
            if(s.equals("-")&&at(i-1).equals("<"))continue;
            if(s.equals("<")&&at(i+1).equals("-")){i++;continue;}
            if(i+1<b&&tokens.get(i).end()==tokens.get(i+1).start()){
                String two=s+at(i+1);
                if(Set.of("||","&&","==","!=","<=",">=","<<",">>","&^").contains(two))s=two;
            }
            if(i==op+width&&op>=0)continue;
            for(int n=0;n<LEVELS.size();n++)if(LEVELS.get(n).contains(s)&&n<=level){
                op=i;level=n;width=s.length();break;
            }
            if(s.length()==2&&at(i).length()==1)i++;
        }
        if(coalesce>=0)return node(Kind.BINARY,a,b,"??",parse(a,coalesce,d),parse(coalesce+1,b,d));
        if(op>=0)return node(Kind.BINARY,a,b,typeText(op,op+width),parse(a,op,d),parse(op+width,b,d));
        if(first.equals("<")&&at(a+1).equals("-"))return node(Kind.UNARY,a,b,"<-",parse(a+2,b,d));
        if(Set.of("!","-","+","^","*","&","new").contains(first))return node(Kind.UNARY,a,b,first,parse(a+1,b,d));
        int open=mate(b-1);
        if(last.equals("}")&&open>a){
            if(first.equals("match")){
                List<Expr> arms=new ArrayList<>();
                boolean fallback=false;
                for(int i=open+1;i<b-1;){
                    int arrow=find(i,b-1,"=>");
                    if(arrow<0)return node(Kind.UNKNOWN,a,b,"");
                    int comma=find(arrow+1,b-1,",");
                    int stop=comma<0?b-1:comma;
                    fallback=at(i).equals("default");
                    arms.add(parse(arrow+1,stop,d));i=stop+1;
                }
                return new Expr(Kind.MATCH,a,b,fallback?"match":"exhaustive",List.copyOf(arms));
            }
            return node(Kind.TYPE,a,b,typeText(a,open));
        }
        if(last.equals(")")&&open>=a){
            if(open==a)return node(Kind.GROUP,a,b,"",parse(a+1,b-1,d));
            if(at(open-1).equals("."))return node(Kind.ASSERTION,a,b,typeText(open+1,b-1),parse(a,open-1,d));
            List<Expr> parts=new ArrayList<>();
            parts.add(parse(a,open,d));
            for(int i=open+1;i<b-1;){
                int comma=find(i,b-1,",");
                int end=comma<0?b-1:comma;
                parts.add(parse(i,end,d));i=end+1;
            }
            return new Expr(Kind.CALL,a,b,"",List.copyOf(parts));
        }
        if(last.equals("]")&&open>a)
            return node(find(open+1,b-1,":")>=0?Kind.SLICE:Kind.INDEX,a,b,typeText(open+1,b-1),parse(a,open,d));
        if(selector(b-2))return node(Kind.MEMBER,a,b,last,parse(a,b-2,d));
        if(typeEnd(a)==b)return node(Kind.TYPE,a,b,typeText(a,b));
        return node(Kind.UNKNOWN,a,b,"");
    }
    boolean selector(int i){return at(i).equals(".")||at(i).equals("?.");}
    int receiverStart(int last){
        int i=last;
        while(i>=0){
            if(mate(i)>=0&&mate(i)<i){
                int start=mate(i);
                if(at(i).equals("}")&&start>0){
                    int left=start-1;
                    while(left>=0&&!Set.of("=",";","return","{","}",",").contains(at(left))&&!endsLine(left+1))left--;
                    return left+1;
                }
                i=start;
                if(i>0&&!endsLine(i)&&(tokens.get(i-1).identifier()||Set.of("]",")").contains(at(i-1)))){i--;continue;}
            }
            if(i>=2&&selector(i-1)){i-=2;continue;}
            break;
        }
        return i;
    }
}
