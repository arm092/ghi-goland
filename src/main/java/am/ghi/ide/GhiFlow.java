package am.ghi.ide;

import java.util.*;
import am.ghi.ide.GhiExpressions.Expr;
import am.ghi.ide.GhiSymbols.Source;
import am.ghi.ide.GhiSymbols.Symbol;

/** Facts hold for a particular lexical declaration, never just for a spelling. */
final class GhiFlow {
    private record Guard(int name,int start,int end) {}
    private record Span(int start,int end) {
        boolean contains(int at){return start<=at&&at<end;}
    }
    private final Map<String,List<Guard>> guards=new HashMap<>();
    private final List<Span> loops=new ArrayList<>(),closures=new ArrayList<>();
    private final Source source;
    private final GhiExpressions p;

    GhiFlow(Source source,List<GhiSyntax.Region> regions){
        this.source=source;
        p=source.expr;
        if(regions.isEmpty())return;
        for(int i=0;i<source.tokens.size();i++){
            if(p.at(i).equals("=>")&&p.at(i+1).equals("{"))closure(i+1);
            if(p.at(i).equals("func")&&p.at(i+1).equals("(")){
                int open=p.find(i+1,p.end(i+1),"{");
                if(open>=0)closure(open);
            }
        }
        for(var region:regions){
            int keyword=source.tokenIndex(region.start());
            int open=p.find(keyword+1,source.tokenIndex(region.end()),"{");
            int close=p.mate(open);
            if(open<0||close<0)continue;
            int semicolon=p.find(keyword+1,open,";");
            int first=semicolon<0?keyword+1:semicolon+1;
            if(p.at(keyword).equals("switch")&&first==open)switchCases(open,close);
            if(p.at(keyword).equals("for")){
                loops.add(new Span(keyword,close));
                int post=p.find(first,open,";");
                condition(first,post<0?open:post,true,open+1,close);
            }
            if(!p.at(keyword).equals("if"))continue;
            Expr test=p.parse(first,open);
            logical(test);
            assume(test,true,open+1,close);
            int end=source.tokenIndex(source.scope(region.start()).parent.end);
            boolean exits=terminates(open,close);
            if(p.at(close+1).equals("else")){
                int other=close+2;
                if(!p.at(other).equals("{")||p.mate(other)<0)continue;
                int last=p.mate(other);
                assume(test,false,other+1,exits?end:last);
                if(!exits&&terminates(other,last))assume(test,true,open+1,end);
            }else if(exits)assume(test,false,close+1,end);
        }
    }
    private void closure(int open){
        closures.add(new Span(open,p.mate(open)<0?source.tokens.size():p.mate(open)));
    }
    private boolean terminates(int open,int close){
        for(int i=open+1;i<close;i=p.next(i))
            if(Set.of("return","throw","continue","break").contains(p.at(i)))return true;
        return false;
    }
    private void switchCases(int open,int close){
        List<Integer> labels=new ArrayList<>();
        for(int i=open+1;i<close;i=p.next(i))if(Set.of("case","default").contains(p.at(i)))labels.add(i);
        List<Expr> missed=new ArrayList<>();
        int fallback=-1,limit=-1;
        boolean fallthrough=false;
        for(int n=0;n<labels.size();n++){
            int label=labels.get(n),end=n+1<labels.size()?labels.get(n+1):close;
            int colon=p.find(label+1,end,":");
            if(colon<0)continue;
            if(!fallthrough){
                if(p.at(label).equals("default")){fallback=colon+1;limit=end;}
                else{
                    for(var test:missed)assume(test,false,colon+1,end);
                    if(p.find(label+1,colon,",")<0)condition(label+1,colon,true,colon+1,end);
                }
            }
            if(p.at(label).equals("case")){
                for(int i=label+1;i<colon;){
                    int comma=p.find(i,colon,",");
                    missed.add(p.parse(i,comma<0?colon:comma));
                    if(comma<0)break;
                    i=comma+1;
                }
            }
            fallthrough=p.find(colon+1,end,"fallthrough")>=0;
        }
        if(fallback>=0)for(var test:missed)assume(test,false,fallback,limit);
    }
    private void condition(int a,int b,boolean truth,int start,int end){
        var test=p.parse(a,b);
        logical(test);
        assume(test,truth,start,end);
    }
    private void logical(Expr e){
        if(e.op().equals("&&")||e.op().equals("||")){
            var right=e.parts().get(1);
            assume(e.child(),e.op().equals("&&"),right.start(),right.end());
        }
        for(var child:e.parts())logical(child);
    }
    private void assume(Expr e,boolean truth,int start,int end){
        if(end<=start)return;
        if(e.kind()==GhiExpressions.Kind.GROUP||e.op().equals("!")){
            assume(e.child(),e.op().equals("!")?!truth:truth,start,end);
        }else if(e.op().equals(truth?"&&":"||")){
            for(var child:e.parts())assume(child,truth,start,end);
        }else if(e.op().equals(truth?"!=":"==")){
            Expr a=e.child(),b=e.parts().get(1);
            Expr name=a.op().equals("nil")?b:b.op().equals("nil")?a:null;
            if(name!=null&&name.kind()==GhiExpressions.Kind.NAME)
                guards.computeIfAbsent(name.op(),k->new ArrayList<>()).add(new Guard(name.start(),start,end));
        }
    }
    private boolean writes(int i){
        int next=i+1;
        while(p.at(next).equals(","))next+=2;
        return p.at(next).equals("=")&&!p.at(next+1).equals("=")||p.at(next).equals(":")&&p.at(next+1).equals("=");
    }
    boolean narrowed(GhiSymbols model,Symbol symbol,int at){
        if(symbol.file!=source.file||symbol.scope==null||symbol.scope.parent==null||symbol.kind.equals("field"))return false;
        for(var guard:guards.getOrDefault(symbol.name,List.of())){
            if(at<guard.start||at>=guard.end||model.symbolAt(source.file,source.tokens.get(guard.name).start())!=symbol)continue;
            if(stable(model,symbol,guard.start,at))return true;
        }
        return false;
    }
    private boolean stable(GhiSymbols model,Symbol symbol,int start,int at){
        int declaration=source.tokenIndex(symbol.offset);
        int end=source.tokenIndex(symbol.scope.end);
        for(int i=declaration+1;i<end;i++){
            if(!p.at(i).equals(symbol.name)||p.at(i-1).equals("."))continue;
            boolean escaped=p.at(i-1).equals("&")&&!p.at(i-2).equals("&");
            for(var closure:closures)if(closure.contains(i)&&!closure.contains(declaration))escaped=true;
            boolean changed=false;
            if(writes(i)){
                changed=i>=start&&i<at;
                for(var loop:loops)if(loop.start>=start&&loop.contains(at)&&loop.contains(i))changed=true;
            }
            if((escaped||changed)&&model.symbolAt(source.file,source.tokens.get(i).start())==symbol)return false;
        }
        return true;
    }
}
