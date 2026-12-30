package am.ghi.ide;

import am.ghi.ide.GhiSymbols.Source;
import am.ghi.ide.GhiSymbols.Symbol;
import com.intellij.psi.PsiFile;
import java.util.ArrayList;
import java.util.List;

/** Declarations supplied by the compiler without a source file in the project. */
final class GhiRuntimeSymbols {
    private GhiRuntimeSymbols() {}

    static List<Symbol> testMembers(Source source){
        List<Symbol> members=new ArrayList<>();
        for(String signature:List.of("T","B","Factory","Equal t want got","NotEqual t unexpected got","True t value","False t value",
            "Contains t text part","Require t ok message","Request t handler method target body headers...",
            "Status t response want","JSONEqual t want got","Fixture t name","FixtureJSON t name","NewFactory build")){
            String[] parts=signature.split(" ");
            Symbol member=new Symbol(parts[0],parts.length==1?"type":"func",-1,source.file,source.scopes.getFirst());
            member.parameters=List.of(parts).subList(1,parts.length);
            if(member.name.equals("FixtureJSON")){
                member.typeParameters=List.of("V");
                member.type="V";
            }
            if(member.name.equals("NewFactory"))member.importNamespace="ghi.test";
            members.add(member);
        }
        return members;
    }
    static List<Symbol> runtimeMembers(Symbol owner){
        if(owner.importNamespace.equals("ghi.test")&&owner.name.equals("Factory")){
            Symbol make=new Symbol("Make","func",-1,owner.file,null);
            make.type=owner.type;
            Symbol many=new Symbol("Many","func",-1,owner.file,null);
            many.parameters=List.of("n int");
            many.type=owner.type.isEmpty()?"":"[]"+owner.type;
            return List.of(make,many);
        }
        if(owner.offset>=0||owner.external!=null||!owner.kind.equals("class"))return List.of();
        List<String> fields=switch(owner.name){
            case "Exception" -> List.of("message string","typeName string","code int","stackTrace []StackFrame");
            case "GoError" -> List.of("cause error");
            case "StackFrame" -> List.of("functionName string","file string","line int");
            default -> List.of();
        };
        List<Symbol> result=new ArrayList<>();
        for(String field:fields){
            int split=field.indexOf(' ');
            Symbol symbol=new Symbol(field.substring(0,split),"field",-1,owner.file,null);
            symbol.type=field.substring(split+1);
            result.add(symbol);
        }
        return result;
    }
    static Symbol builtin(String name,PsiFile file){
        List<String> parameters=switch(name){
            case "Exception"->List.of("message string = \"\"","code int = 0");
            case "GoError"->List.of("cause error","code int = 0");
            case "StackFrame"->List.of("functionName string","file string","line int");
            default->null;
        };
        if(parameters==null)return null;
        Symbol symbol=new Symbol(name,"class",-1,file,null);symbol.parameters=parameters;
        if(name.equals("GoError"))symbol.base="Exception";
        return symbol;
    }
}
