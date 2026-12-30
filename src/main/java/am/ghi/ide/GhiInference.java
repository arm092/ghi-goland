package am.ghi.ide;

import am.ghi.ide.GhiExpressions.Expr;
import am.ghi.ide.GhiExpressions.Kind;
import am.ghi.ide.GhiSymbols.Source;
import am.ghi.ide.GhiSymbols.Symbol;
import com.intellij.psi.PsiFile;
import java.util.*;

/** Per-query evaluation. A type name retains the file in which its imports are meaningful. */
final class GhiInference {
    record Binding(int start,int end,int slot,int count,boolean range) {}
    record Value(String type,PsiFile file) {
        Value with(String text){return new Value(text,file);}
        String base(){return type.replaceFirst("^[?*&]+","");}
        boolean channel(){return base().startsWith("chan ")||base().startsWith("<-chan ");}
        boolean map(){return base().startsWith("map[");}
        Value component(boolean key){
            String s=base();
            if(channel())return key?null:with(s.substring(s.indexOf(' ')+1).trim());
            if(s.equals("string"))return with(key?"int":"byte");
            if(!s.startsWith("[")&&!map())return null;
            int start=s.indexOf('['),depth=0;
            for(int i=start;i<s.length();i++){
                if(s.charAt(i)=='[')depth++;
                if(s.charAt(i)==']'&&--depth==0)
                    return with(key?(map()?s.substring(start+1,i):"int"):s.substring(i+1));
            }
            return null;
        }
    }
    private final GhiSymbols model;
    private final Map<Source,GhiCheckedTypes.View> checked=new IdentityHashMap<>();
    private String checked(Source s,int start,int end){
        if(start<0||end<=start||end>s.tokens.size())return null;
        if(!checked.containsKey(s))checked.put(s,GhiCheckedTypes.current(s.file));
        var view=checked.get(s);
        return view==null?null:view.exact(s.tokens.get(start).start(),s.tokens.get(end-1).end());
    }
    Value checkedValue(Source s,int start,int end,int slot){
        String type=checked(s,start,end);
        if(type==null)return null;
        if(type.startsWith("untyped "))type=type.substring(8);
        if(type.startsWith("(")&&type.endsWith(")")){
            var results=GhiGenericTypes.split(type.substring(1,type.length()-1));
            if(slot>=results.size())return null;
            type=results.get(slot);
        }else if(slot!=0)return null;
        return new Value(type,s.file);
    }
    final Set<Symbol> resolving=new HashSet<>();
    private record Position(Source source,int token) {}
    private final Map<Position,Symbol> receivers=new HashMap<>();
    private int depth;
    Symbol receiver(Source source,int token,java.util.function.Supplier<Symbol> compute){
        var key=new Position(source,token);
        if(receivers.containsKey(key))return receivers.get(key);
        if(depth>=80)return null;
        depth++;
        try{
            receivers.put(key,null);
            Symbol result=compute.get();
            receivers.put(key,result);
            return result;
        }finally{depth--;}
    }
    private final Map<Symbol,Value> memo=new IdentityHashMap<>();
    GhiInference(GhiSymbols model){this.model=model;}

    Symbol nominal(Value v){
        if(v==null||v.type.startsWith("func(")||v.base().isEmpty()||v.map()||v.channel()||v.base().startsWith("["))return null;
        Symbol type=model.type(v.base(),v.file);
        return type==null?null:GhiSymbols.instantiate(type,v.base());
    }
    Value binding(Symbol symbol){
        if(symbol==null)return null;
        if(memo.containsKey(symbol))return memo.get(symbol);
        if(resolving.size()>64||!resolving.add(symbol))return null;
        try{
            var s=model.sources.get(symbol.file);
            if(s==null)return null;
            Binding binding=symbol.binding;
            if(binding==null&&symbol.initializer>=0)
                binding=new Binding(symbol.initializer,s.expr.end(symbol.initializer),0,1,false);
            Value value;
            if(binding!=null)value=initializer(s,binding);
            else if(symbol.kind.equals("func")||symbol.callable)value=null;
            else if(Set.of("class","interface","enum","type","typeImport").contains(symbol.kind))
                value=new Value(symbol.name,s.file);
            else value=symbol.type.isEmpty()?null:new Value(symbol.type,s.file);
            memo.put(symbol,value);
            return value;
        }finally{resolving.remove(symbol);}
    }
    Value at(Symbol symbol,Source source,int token){
        Value value=binding(symbol);
        if(value!=null&&value.type.startsWith("?")&&source.flow.narrowed(model,symbol,token))
            return value.with(value.type.substring(1));
        return value;
    }
    private Value expand(Value value){
        for(int depth=0;value!=null&&depth<16;depth++){
            if(value.base().startsWith("[")||value.map()||value.channel())break;
            Symbol declaration=model.type(value.base(),value.file);
            if(declaration==null||declaration.underlying.isEmpty())break;
            var params=GhiGenericTypes.bind(declaration.typeParameters,GhiGenericTypes.arguments(value.base()));
            value=new Value(GhiGenericTypes.substitute(declaration.underlying,params),declaration.file);
        }
        return value;
    }
    private Value initializer(Source s,Binding b){
        var p=s.expr;
        int start=b.start,stop=b.end;
        if(start>=stop)return null;
        if(b.range){
            Value iterable=expand(eval(s,p.parse(start,stop),0));
            if(iterable==null)return null;
            if(iterable.channel())return b.count==1?iterable.component(false):null;
            if(iterable.base().equals("string")&&b.slot==1)return iterable.with("rune");
            if(iterable.base().equals("int")&&b.count==1)return iterable;
            return iterable.component(b.slot==0);
        }
        if(p.find(start,stop,",")>=0){
            for(int i=0;i<b.slot;i++){
                int comma=p.find(start,stop,",");
                if(comma<0)return null;
                start=comma+1;
            }
            int comma=p.find(start,stop,",");
            return eval(s,p.parse(start,comma<0?stop:comma),0);
        }
        Expr expr=p.parse(start,stop);
        if(b.slot==1&&(expr.kind()==Kind.ASSERTION||expr.op().equals("<-")||expr.kind()==Kind.INDEX)){
            if(expr.kind()==Kind.INDEX){
                Value target=expand(eval(s,expr.child(),0));
                if(target==null||!target.map())return null;
            }
            return new Value("bool",s.file);
        }
        Value value=eval(s,expr,b.slot);
        return expr.kind()==Kind.ASSERTION&&b.count>1?optional(value):value;
    }
    Value ending(Source s,int last){
        var p=s.expr;
        return eval(s,p.parse(p.receiverStart(last),last+1),0);
    }
    private Symbol resolve(Source s,int index){
        return model.resolveToken(s,index,new HashSet<>(),this);
    }
    private Value eval(Source s,Expr e,int slot){
        // A comma-ok read is lowered to a tuple. Its bound class value can still be absent.
        if(e.kind()!=Kind.INDEX&&e.kind()!=Kind.ASSERTION&&!e.op().equals("<-")){
            Value verified=checkedValue(s,e.start(),e.end(),slot);
            if(verified!=null)return verified;
        }
        if(slot!=0&&e.kind()!=Kind.CALL&&e.kind()!=Kind.GROUP)return null;
        switch(e.kind()){
            case UNKNOWN,ARROW: return null;
            case TYPE: return new Value(e.op(),s.file);
            case ASSERTION: return new Value(e.op(),s.file);
            case GROUP: return eval(s,e.child(),slot);
            case NAME: return at(resolve(s,e.start()),s,e.start());
            case MEMBER: {
                Symbol member=resolve(s,e.end()-1);
                if(member==null||member.kind.equals("func"))return null;
                Value value=binding(member);
                if(value==null)return null;
                value=substitute(value,ownerBindings(s,e.end()-1,member),s.file);
                return s.expr.at(e.end()-2).equals("?.")?lift(value):value;
            }
            case LITERAL: {
                String literal=e.op();
                String type=switch(literal){
                    case "true","false"->"bool";
                    case "nil"->"nil";
                    default->literal.startsWith("\"")||literal.charAt(0)==96?"string":
                        literal.startsWith("'")?"rune":literal.contains(".")?"float64":"int";
                };
                return new Value(type,s.file);
            }
            case UNARY: {
                Value operand=eval(s,e.child(),0);
                if(operand==null)return null;
                if(e.op().equals("<-"))return received(operand);
                if(e.op().equals("!"))return operand.with("bool");
                return operand;
            }
            case BINARY: {
                if(Set.of("==","!=","<",">","<=",">=","&&","||").contains(e.op()))return new Value("bool",s.file);
                Value left=eval(s,e.child(),0),right=eval(s,e.parts().get(1),0);
                if(e.op().equals("??")){
                    if(left==null||right==null)return null;
                    if(left.type.equals("nil"))return right;
                    if(!left.type.startsWith("?"))return null;
                    if(right.type.equals("nil"))return left;
                    return sameType(left,right)?right:null;
                }
                return left!=null&&right!=null&&left.type.equals(right.type)&&nominal(left)==null?left:null;
            }
            case MATCH,CONDITIONAL: {
                if(e.op().equals("exhaustive")&&!exhaustive(s,e))return null;
                Value result=null;
                boolean nullable=false;
                for(int i=e.kind()==Kind.MATCH?0:1;i<e.parts().size();i++){
                    Value candidate=eval(s,e.parts().get(i),0);
                    if(candidate==null)return null;
                    if(candidate.type.equals("nil")){nullable=true;continue;}
                    nullable|=candidate.type.startsWith("?");
                    if(result==null)result=candidate;
                    else if(!sameType(result,candidate)){
                        var left=nominal(result);
                        var right=nominal(candidate);
                        if(left==null&&right==null&&Set.of("int","rune","float64","complex128").contains(result.type)
                            &&Set.of("int","rune","float64","complex128").contains(candidate.type)){
                            var order=List.of("int","rune","float64","complex128");
                            if(order.indexOf(candidate.type)>order.indexOf(result.type))result=candidate;
                        }else if(model.assignableView(left,right))result=candidate;
                        else if(!model.assignableView(right,left))return null;
                    }
                }
                return result!=null&&nullable?result.with("?"+result.base()):result;
            }
            case INDEX,SLICE: {
                Value collection=expand(eval(s,e.child(),0));
                if(collection==null||!collection.map()){
                    Value verified=checkedValue(s,e.start(),e.end(),slot);
                    if(verified!=null)return verified;
                }
                if(collection==null||collection.channel())return null;
                if(e.kind()==Kind.INDEX){
                    Value item=collection.component(false);
                    return collection.map()?optional(item):item;
                }
                if(collection.base().equals("string"))return collection;
                Value element=collection.component(false);
                return element==null||collection.map()?null:element.with("[]"+element.type);
            }
            case CALL: return call(s,e,slot);
            default: return null;
        }
    }
    private boolean exhaustive(Source s,Expr match){
        var p=s.expr;
        int open=p.mate(match.end()-1);
        Symbol subject=nominal(eval(s,p.parse(match.start()+1,open),0));
        if(subject==null||!subject.kind.equals("enum")||!subject.base.isEmpty()||subject.body==null)return false;
        Set<Symbol> remaining=new HashSet<>();
        for(var group:subject.body.names.values())for(var member:group)
            if(member.kind.equals("enumCase"))remaining.add(member);
        int start=open+1;
        for(var arm:match.parts()){
            int arrow=arm.start()-1;
            for(int i=start;i<arrow;){
                int comma=p.find(i,arrow,",");
                int end=comma<0?arrow:comma;
                Expr test=p.parse(i,end);
                while(test.kind()==Kind.GROUP)test=test.child();
                if(test.kind()!=Kind.MEMBER||!remaining.remove(resolve(s,test.end()-1)))return false;
                if(comma<0)break;
                i=comma+1;
            }
            start=arm.end()+1;
        }
        return remaining.isEmpty();
    }
    private Value lift(Value value){
        return value==null||value.type.startsWith("?")?value:value.with("?"+value.type);
    }
    private Value optional(Value value){
        if(value==null||value.type.startsWith("?"))return value;
        Symbol type=nominal(value);
        return type!=null&&type.kind.equals("class")?value.with("?"+value.type):value;
    }
    private Value received(Value operand){
        Value channel=expand(operand);
        return channel!=null&&channel.channel()?optional(channel.component(false)):null;
    }
    private boolean sameType(Value a,Value b){
        if(a.file==b.file&&a.base().equals(b.base()))return true;
        Symbol left=nominal(a),right=nominal(b);
        return left!=null&&right!=null&&left.file==right.file&&left.offset==right.offset&&left.name.equals(right.name)
            &&GhiGenericTypes.arguments(a.type).equals(GhiGenericTypes.arguments(b.type));
    }
    private Map<String,String> ownerBindings(Source s,int name,Symbol method){
        if(method.scope==null||method.scope.owner==null||!s.expr.selector(name-1))return Map.of();
        Symbol owner=method.scope.owner;
        if(owner.typeParameters.isEmpty())return Map.of();
        Symbol receiver=model.receiver(s,name-2,new HashSet<>(),this);
        Symbol view=model.ownerView(model.asType(receiver,s.file,this),owner);
        return view==null?Map.of():GhiGenericTypes.bind(owner.typeParameters,GhiGenericTypes.arguments(view.type));
    }
    private Value substitute(Value value,Map<String,String> bindings,PsiFile caller){
        if(bindings.isEmpty())return value;
        String concrete=GhiGenericTypes.substitute(value.type,bindings);
        return concrete.equals(value.type)?value:new Value(concrete,caller);
    }
    private Value invoke(Value callable,int slot){
        if(callable==null||!callable.type.startsWith("func("))return null;
        int depth=0;
        for(int i=4;i<callable.type.length();i++){
            char ch=callable.type.charAt(i);
            if(ch=='(')depth++;
            if(ch==')'&&--depth==0){
                String signature=callable.type.substring(i+1).trim();
                String result=resultSlot(signature,slot);
                return result==null?null:callable.with(result);
            }
        }
        return null;
    }
    private Value call(Source s,Expr e,int slot){
        Expr target=e.child();
        var p=s.expr;
        List<String> explicit=List.of();
        if(target.kind()==Kind.INDEX){
            explicit=GhiGenericTypes.split(target.op());
            target=target.child();
        }
        if(target.kind()!=Kind.NAME&&target.kind()!=Kind.MEMBER)return invoke(eval(s,e.child(),0),slot);
        int name=target.end()-1;
        Symbol function=resolve(s,name);
        if(function==null&&target.kind()==Kind.NAME){
            if(slot>0)return null;
            if(Set.of("len","cap","copy").contains(target.op()))return new Value("int",s.file);
            if(GhiGoSymbols.BASIC.contains(target.op())&&e.parts().size()==2)return new Value(target.op(),s.file);
            if(e.parts().size()<2)return null;
            Expr arg=e.parts().get(1);
            if(target.op().equals("make"))return new Value(p.typeText(arg.start(),arg.end()),s.file);
            if(target.op().equals("append"))return eval(s,arg,0);
            return null;
        }
        if(function==null)return null;
        var aliasTarget=model.methodValue(function);
        if(aliasTarget!=null)function=aliasTarget;
        if(function.external!=null){
            String primitive=GhiGoSymbols.basicResult(function,slot);
            if(primitive!=null)return primitive.isEmpty()?null:new Value(primitive,s.file);
            Symbol nativeType=GhiGoSymbols.resultType(function,slot);
            if(nativeType==null)return null;
            for(var group:s.scopes.getFirst().names.values())for(Symbol alias:group)
                if(alias.kind.equals("import")&&alias.importNamespace.equals(nativeType.importNamespace))
                    return new Value(alias.name+"."+nativeType.name,s.file);
            return null;
        }
        if(function.kind.equals("class")||function.kind.equals("typeImport"))
            return slot==0?new Value(p.typeText(target.start(),e.child().end()),s.file):null;
        if(!function.kind.equals("func")&&!function.callable)return invoke(eval(s,e.child(),0),slot);
        var bindings=new HashMap<>(ownerBindings(s,name,function));
        bindings.putAll(GhiGenericTypes.bind(function.typeParameters,explicit));
        if(!function.typeParameters.isEmpty()&&explicit.isEmpty()&&!inferArguments(s,e,function,bindings))return null;
        String signature=function.resultSignature.isBlank()?function.type:function.resultSignature.trim();
        String selected=resultSlot(signature,slot);
        if(selected==null)return null;
        Value result=substitute(new Value(selected,function.file),bindings,s.file);
        return p.at(name-1).equals("?.")?lift(result):result;
    }
    private static String resultSlot(String signature,int slot){
        if(signature.startsWith("(")&&signature.endsWith(")")){
            List<String> results=GhiGenericTypes.split(signature.substring(1,signature.length()-1));
            if(slot>=results.size())return null;
            if(slot==results.size()-1&&results.get(slot).trim().matches("(?:[\\p{L}_][\\p{L}\\p{N}_]*\\s+)?error"))return null;
            signature=results.get(slot).trim();
            if(!signature.startsWith("chan ")&&!signature.startsWith("<-chan ")&&signature.matches("[\\p{L}_][\\p{L}\\p{N}_]*\\s+.*"))
                signature=signature.split("\\s+",2)[1];
        }else if(slot!=0||signature.equals("error"))return null;
        return signature.isBlank()?null:signature;
    }
    boolean inferArguments(Source s,Expr e,Symbol function,Map<String,String> bindings){
        if(e.kind()!=Kind.CALL)return false;
        for(int i=0;i<function.parameters.size()&&i+1<e.parts().size();i++){
            Expr argument=e.parts().get(i+1);
            int formal=i;
            if(s.expr.at(argument.start()+1).equals(":")){
                formal=new ArrayList<>(function.formals.keySet()).indexOf(s.expr.at(argument.start()));
                if(formal<0||formal>=function.parameters.size())return false;
                argument=s.expr.parse(argument.start()+2,argument.end());
            }
            String[] parts=function.parameters.get(formal).trim().split("\\s+",2);
            if(parts.length!=2)continue;
            if(argument.kind()==Kind.ARROW&&parts[1].startsWith("func(")){
                String result=parts[1].substring(parts[1].lastIndexOf(')')+1).trim();
                if(!argument.op().isEmpty()&&!unify(result,argument.op(),function.typeParameters,bindings))return false;
                continue;
            }
            Value actual=eval(s,argument,0);
            if(actual!=null&&!unify(parts[1].split("=")[0].trim(),actual.type,function.typeParameters,bindings))return false;
        }
        return true;
    }
    private boolean unify(String pattern,String actual,List<String> vars,Map<String,String> bindings){
        while(pattern.startsWith("[]")&&actual.startsWith("[]")){
            pattern=pattern.substring(2);actual=actual.substring(2);
        }
        if(vars.contains(pattern)){
            String prior=bindings.putIfAbsent(pattern,actual);
            return prior==null||prior.equals(actual);
        }
        if(pattern.startsWith("map[")&&actual.startsWith("map[")){
            Value formal=new Value(pattern,null),value=new Value(actual,null);
            if(formal.component(true)==null||value.component(true)==null)return false;
            return unify(formal.component(true).type,value.component(true).type,vars,bindings)
                &&unify(formal.component(false).type,value.component(false).type,vars,bindings);
        }
        if(pattern.startsWith("chan ")&&actual.startsWith("chan "))
            return unify(pattern.substring(5),actual.substring(5),vars,bindings);
        if(!GhiGenericTypes.base(pattern).equals(GhiGenericTypes.base(actual)))return true;
        var params=GhiGenericTypes.arguments(pattern);
        var args=GhiGenericTypes.arguments(actual);
        for(int i=0;i<Math.min(params.size(),args.size());i++)
            if(!unify(params.get(i),args.get(i),vars,bindings))return false;
        return true;
    }
}
