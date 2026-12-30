package am.ghi.ide;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

public class GhiSemanticTest extends BasePlatformTestCase {
    /** Point GHI_TEST_CORPUS at project directories with main.ghi and the matching analyze --json --types output. */
    public void testCompilerCorpusRanges() throws Exception {
        String corpus=System.getenv("GHI_TEST_CORPUS");
        if(corpus==null)return;
        int count=0;
        try(var projects=java.nio.file.Files.list(java.nio.file.Path.of(corpus))){
            for(var project:projects.toList()){
                var report=project.resolve("actual.json");
                if(!java.nio.file.Files.isRegularFile(report))continue;
                var path=project.resolve("main.ghi").toAbsolutePath().normalize();
                byte[] bytes=java.nio.file.Files.readAllBytes(path);
                String source=new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
                String sha=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                String json=java.nio.file.Files.readString(report);
                var root=com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                assertTrue(path.toString(),root.getAsJsonArray("diagnostics").isEmpty());
                var index=GhiCheckedTypes.parse(json,path,sha,source);
                if(!root.has("expressionTypes"))continue;
                assertNotNull(path.toString(),index);
                for(var element:root.getAsJsonArray("expressionTypes")){
                    var range=element.getAsJsonObject();
                    int start=new String(bytes,0,range.get("start").getAsInt(),java.nio.charset.StandardCharsets.UTF_8).length();
                    int end=new String(bytes,0,range.get("end").getAsInt(),java.nio.charset.StandardCharsets.UTF_8).length();
                    assertEquals(path.toString(),range.get("type").getAsString(),index.exact(start,end));
                    count++;
                }
            }
        }
        assertTrue(count>0);
    }

    private static final String HEADER="""
        namespace main
        class User { public name string }
        class Order { public number int }
        class Box[T any] { public values []T
            public func pair() (T, bool) { return this.values[0], true }
        }
        func pair() (user User, order Order) { return User(), Order() }
        func users() []User { return []User{} }
        func buildLookup() func(int) (User, error) {
            return func(id int) (User, error) { return User(), nil }
        }
        func first[T any](items []T) T { return items[0] }
        """;
    private void check(String statements,String... accesses){
        String text=HEADER+"func use(ok bool, usersById map[int]User, incoming <-chan User, box Box[User]) {\n"+statements+"\n}";
        var file=myFixture.configureByText("main.ghi",text);
        var model=GhiSymbols.forFile(file);
        for(String access:accesses){
            int start=text.lastIndexOf(access);
            assertTrue(access,start>=0);
            String member=access.substring(access.lastIndexOf('.')+1);
            int offset=start+access.length()-member.length();
            var target=model.resolve(file,offset);
            assertNotNull(access,target);
            assertEquals(access,text.indexOf(member+" "),target.getTextOffset());
            assertTrue(access,model.complete(file,offset).stream().anyMatch(x->x.name.equals(member)));
        }
    }
    public void testTupleAndParallelBindings(){
        check("""
            a, b := pair()
            x, y := Order(), User()
            _, other := pair()
            value, found := box.pair()
            println(a.name, b.number, x.number, y.name, other.number, value.name)
            ""","a.name","b.number","x.number","y.name","other.number","value.name");
    }
    public void testCollections(){
        check("""
            list := []User{User()}
            cache := make(map[string][]User)
            result, exists := usersById[0]
            table := map[int]User{0: User()}
            for k, v := range table { println(v.name) }
            for _, item := range users() { println(item.name) }
            println(cache["a"][0].name, users()[0].name, list[1:][0].name, result.name)
            println(box.values[0].name, first(list).name)
            ""","v.name","item.name","cache[\"a\"][0].name","users()[0].name","list[1:][0].name","result.name",
                "box.values[0].name","first(list).name");
    }
    public void testBranchesAndGroups(){
        check("""
            picked := ok ? User() : nil
            item := match 1 {
                1, 2 => ok ? User() : User(),
                default => nil,
            }
            println(picked.name, item.name, (ok ? User() : User()).name)
            ""","picked.name","item.name","(ok ? User() : User()).name");
    }
    public void testChannels(){
        check("""
            queue := make(chan User, 1)
            user, open := <-queue
            for u := range incoming { println(u.name) }
            select {
              case v := <-incoming: println(v.name)
              case v := <-make(chan Order): println(v.number)
            }
            println(user.name, (<-incoming).name)
            ""","u.name","user.name","v.name","v.number","(<-incoming).name");
    }
    public void testUnknownAndOutOfScope(){
        String text=HEADER+"""
            func main(){
                select { case x := <-make(chan User): println(x.name); default: println(x.name) }
                bad := true ? User() : Order()
                cycle := cycle
                println(x.name,bad.name,cycle.name)
            }
            """;
        var file=myFixture.configureByText("main.ghi",text);
        var model=GhiSymbols.forFile(file);
        for(String use:java.util.List.of("x.name","bad.name","cycle.name")){
            int pos=text.lastIndexOf(use)+use.indexOf('.')+1;
            assertNull(use,model.resolve(file,pos));
            assertFalse(use,model.complete(file,pos).stream().anyMatch(m->m.name.equals("name")));
        }
        assertNull(model.resolve(file,text.indexOf("x.name",text.indexOf("default"))));
    }
    public void testHeaderScopesAndNativeStructs(){
        String text=HEADER+"""
            type Reply struct {
                Data struct {
                    Owner User
                }
            }
            func main(){
                var reply Reply
                if person := reply.Data.Owner; true { println(person.name) }
                for idx := 0; idx < 3; idx++ { println(idx) }
                switch id := 1; id {
                    case 1: record := User(); println(record.name)
                    case 2: record := Order(); println(record.number)
                }
                println(person, idx, id, record)
            }
            """;
        var file=myFixture.configureByText("main.ghi",text);
        var model=GhiSymbols.forFile(file);
        for(String name:java.util.List.of("person","idx","id","record"))
            assertNull(name,model.resolve(file,text.lastIndexOf(name)));
        for(String name:java.util.List.of("person.name","record.name","record.number","reply.Data.Owner")){
            int pos=text.indexOf(name)+name.lastIndexOf('.')+1;
            assertNotNull(name,model.resolve(file,pos));
        }
        assertEquals(text.indexOf("idx :="),model.resolve(file,text.indexOf("idx <")).getTextOffset());
    }
    public void testTypedContainersAndCommaOk(){
        String text=HEADER+"""
            func use(input map[string]User, ch chan User){
                var user = input["x"]
                item, present := input["x"]
                event, open := <-ch
                value := true ? user : nil
                println(item.name,event.name,value.name)
            }
            """;
        var file=myFixture.configureByText("main.ghi",text);
        var model=GhiSymbols.forFile(file);
        var inference=new GhiInference(model);
        for(var pair:java.util.Map.of("user =","?User","present","bool","open","bool","event,","?User","value :=","?User").entrySet())
            assertEquals(pair.getKey(),pair.getValue(),inference.binding(model.symbolAt(file,text.indexOf(pair.getKey()))).type());
    }
    public void testShadowingAndExplicitDeclarations(){
        check("""
            var a, b = pair()
            var u, v User
            outer := User()
            if ok {
                outer := outer
                println(outer.name)
            }
            println(a.name,b.number,u.name,v.name)
            ""","a.name","b.number","u.name","v.name","outer.name");
    }
    public void testFactoryBatchAndGenericFixture(){
        var file=myFixture.configureByText("users.ghi","""
            namespace tests
            import ghi.test
            class User { public name string }
            func TestUser(t *test.T) {
                f := test.NewFactory((n int) User => { return User() })
                batch := f.Many(3)
                println(batch[1].name)
                rows := test.FixtureJSON[[]User](t, "items.json")
                for _, row := range rows { println(row.name) }
            }
            """);
        var model=GhiSymbols.forFile(file);
        for(String name:java.util.List.of("batch[1].name","row.name")){
            int offset=file.getText().indexOf(name)+name.indexOf('.')+1;
            assertNotNull(name,model.resolve(file,offset));
        }
    }
    public void testNamedCollectionsAndCrossFileResults(){
        var type=myFixture.addFileToProject("store/user.ghi","namespace store\npublic class User { public title string }");
        myFixture.addFileToProject("store/users.ghi","namespace store\npublic type Users []User");
        myFixture.addFileToProject("store/fetch.ghi","namespace store\npublic func fetch() ([]User, bool) { return []User{}, true }");
        var file=myFixture.configureByText("main.ghi","""
            namespace main
            import store as db
            func use(all db.Users) {
                people, exists := db.fetch()
                for _, person := range all { println(person.title) }
                println(people[0].title)
            }
            """);
        var model=GhiSymbols.forFile(file);
        for(String name:java.util.List.of("person.title","people[0].title")){
            int offset=file.getText().indexOf(name)+name.lastIndexOf('.')+1;
            var target=model.resolve(file,offset);
            assertNotNull(name,target);
            assertSame(type,target.getContainingFile());
        }
    }
    public void testControlFlowProofsAndInvalidations(){
        String text=HEADER+"""
            func check(a ?User, b ?User, c ?User, flag bool){
                if !(nil == a) { reversed := a }
                if b == nil || !flag { return }
                after := b
                switch {
                    case c == nil: return
                    default: fallback := c
                }
                switch {
                    case flag: fallthrough
                    case a != nil: unsafe := a
                }
                if a != nil {
                    for i := 0; i < 2; i++ { loop := a; a = nil }
                }
            }
            func captured(u ?User){
                reset := func(){ u = nil }
                if u != nil { reset(); capture := u }
            }
            func escaped(v ?User){
                ptr := &v
                if v != nil { *ptr = nil; address := v }
            }
            func shadowed(w ?User){
                if w != nil { if true { w := User(); w = User() }; keep := w }
            }
            """;
        var file=myFixture.configureByText("proofs.ghi",text);
        var model=GhiSymbols.forFile(file);
        var inference=new GhiInference(model);
        for(String name:java.util.List.of("reversed","after","fallback","unsafe","loop","capture","address","keep")){
            var symbol=model.symbolAt(file,text.indexOf(name+" :="));
            assertNotNull(name,symbol);
            var value=inference.binding(symbol);
            assertNotNull(name,value);
            assertEquals(name,java.util.Set.of("unsafe","loop","capture","address").contains(name)?"?User":"User",value.type());
        }
    }
    public void testPromotedFieldsNamedArgumentsAndOptionalAccess(){
        String text="""
            namespace main
            public final class Person {
                constructor(public readonly id int, public name string, public nickname ?string = nil) {}
                public final func label(prefix string = "") string { return prefix + (this.nickname ?? this.name) }
            }
            func use(optional ?Person) {
                person := new Person(name: "Ada", id: 1)
                person.nickname ??= "A"
                age := optional?.id
                display := optional?.label(prefix: "@") ?? "Guest"
                selected := optional ?? person
                println(selected.name)
            }
            """;
        var file=myFixture.configureByText("promoted.ghi",text);
        var model=GhiSymbols.forFile(file);
        var inference=new GhiInference(model);
        for(var pair:java.util.Map.of("age","?int","display","string","selected","Person").entrySet()){
            var actual=inference.binding(model.symbolAt(file,text.indexOf(pair.getKey()+" :=")));
            assertNotNull(pair.getKey(),actual);
            assertEquals(pair.getKey(),pair.getValue(),actual.type());
        }
        assertTrue(model.symbolAt(file,text.indexOf("Person {")).finalMember);
        assertTrue(model.symbolAt(file,text.indexOf("label(")).finalMember);
        assertTrue(model.symbolAt(file,text.indexOf("id int")).readonly);
        assertEquals(text.indexOf("id int"),model.resolve(file,text.indexOf("id:")).getTextOffset());
        assertEquals(text.indexOf("name string"),model.resolve(file,text.lastIndexOf("name)")).getTextOffset());
        assertEquals(1,model.callAt(file,text.indexOf("Ada")).parameter());
        assertEquals(0,model.callAt(file,text.indexOf("id: 1")+4).parameter());
        assertEquals(text.indexOf("prefix string"),model.resolve(file,text.indexOf("prefix:")).getTextOffset());
    }
    public void testGenericMapMethodAndNamedInference(){
        String text=HEADER+"""
            class Batch[T any] {
                public func map[R any](transform func(T) R) []R { return []R{} }
            }
            func keep[T any](value T, count int = 1) T { return value }
            func use(batch Batch[int]){
                users := batch.map[User]((n int) User => { return User() })
                orders := batch.map((n int) Order => { return Order() })
                person := keep(count: 2, value: User())
                println(users[0].name, orders[0].number, person.name)
            }
            """;
        var file=myFixture.configureByText("batch.ghi",text);
        var model=GhiSymbols.forFile(file);
        for(String access:java.util.List.of("users[0].name","orders[0].number","person.name")){
            int offset=text.lastIndexOf(access)+access.lastIndexOf('.')+1;
            assertNotNull(access,model.resolve(file,offset));
        }
        assertEquals(text.indexOf("map[R"),model.resolve(file,text.indexOf("map[User")).getTextOffset());
    }
    public void testExhaustiveEnumsAndImplicitInterfaces(){
        String text=HEADER+"""
            enum Mode { Fast, Slow, }
            interface Reader[T any] { func read() T }
            class FileReader { public func read() User { return User() } }
            func choose(flag bool, mode Mode, reader Reader[User]){
                selected := match mode { Mode.Fast => User(), Mode.Slow => User(), }
                partial := match mode { Mode.Fast => User(), }
                duplicate := match mode { Mode.Fast, Mode.Fast => User(), Mode.Slow => User(), }
                merged := flag ? FileReader() : reader
                println(selected.name, merged.read().name)
            }
            """;
        var file=myFixture.configureByText("enum.ghi",text);
        var model=GhiSymbols.forFile(file);
        var inference=new GhiInference(model);
        for(String name:java.util.List.of("partial","duplicate"))
            assertNull(name,inference.binding(model.symbolAt(file,text.indexOf(name+" :="))));
        for(String name:java.util.List.of("selected.name","merged.read().name")){
            int offset=text.indexOf(name)+name.lastIndexOf('.')+1;
            assertNotNull(name,model.resolve(file,offset));
        }
        assertEquals("Reader[User]",inference.binding(model.symbolAt(file,text.indexOf("merged :="))).type());
    }
    public void testChainedFunctionResults(){
        check("""
            factory := buildLookup()
            user := factory(7)
            other := buildLookup()(8)
            println(user.name, other.name)
            ""","user.name","other.name");
    }
    public void testFunctionValuesAndBridge(){
        check("""
            literal := func(id int) (User, error) { return User(), nil }
            alias := literal
            created := alias(1)
            var lookup func(int) (Order, error)
            found := lookup(2)
            println(created.name,found.number)
            ""","created.name","found.number");
    }
    public void testNullableControlFlow(){
        String text=HEADER+"""
            func use(user ?User, ok bool) {
                if ok && user != nil {
                    inside := user
                    user = nil
                    changed := user
                }
                outside := user
                if user == nil { return }
                confirmed := user
                user = nil
                invalidated := user
            }
            """;
        var file=myFixture.configureByText("main.ghi",text);
        var model=GhiSymbols.forFile(file);
        var inference=new GhiInference(model);
        for(String name:java.util.List.of("inside","confirmed","changed","outside","invalidated")){
            var local=model.symbolAt(file,text.indexOf(name+" :="));
            assertEquals(name,java.util.Set.of("inside","confirmed").contains(name)?"User":"?User",inference.binding(local).type());
        }
    }
    public void testGenericParameterHintsAndMapValues(){
        String text=HEADER+"""
            func read[K comparable, V any](items map[K]V, key K) V { return items[key] }
            func use(table map[string]User) { println(read(table, "x").name) }
            """;
        var file=myFixture.configureByText("main.ghi",text);
        var model=GhiSymbols.forFile(file);
        assertNotNull(model.resolve(file,text.lastIndexOf("name")));
        var call=model.callAt(file,text.lastIndexOf("\"x\""));
        assertEquals(java.util.List.of("items map[string]User","key string"),call.symbol().parameters);
    }
    public void testIncompleteEditorCompletionAndRename(){
        String source="namespace main\nclass Person { public label string\n public active bool }\n";
        myFixture.configureByText("partial.ghi",source+"func use(list []Person){ list[0].<caret>");
        myFixture.completeBasic();
        assertContainsElements(myFixture.getLookupElementStrings(),"label","active");
        myFixture.configureByText("rename.ghi","namespace rename\nclass Member { public title string }\n"
            +"func pair() (Member, bool) { return Member(), true }\n"
            +"func use(){ person, ok := pair(); if ok { println(person.<caret>title) } }");
        myFixture.renameElementAtCaret("caption");
        assertTrue(myFixture.getFile().getText().contains("public caption string"));
        assertTrue(myFixture.getFile().getText().contains("person.caption"));
    }
    public void testCompletionShowsNarrowedType(){
        myFixture.configureByText("hint.ghi",HEADER+"""
            func use(candidate ?User) {
                candidateLabel := "value"
                if candidate != nil { println(cand<caret>) }
            }
            """);
        var variants=myFixture.completeBasic();
        assertNotNull(variants);
        var item=java.util.Arrays.stream(variants).filter(x->x.getLookupString().equals("candidate")).findFirst().orElseThrow();
        var presentation=new com.intellij.codeInsight.lookup.LookupElementPresentation();
        item.renderElement(presentation);
        assertEquals("parameter User",presentation.getTypeText());
    }
    public void testCyclesAndBrokenExpressions(){
        for(String expression:java.util.List.of("match ok { true => User(),","first([]User{","list[","true ? User() :", "(((((((", "cache[missing]")){
            String source=HEADER+"func use(){ value := "+expression+"\n";
            var file=myFixture.configureByText("broken.ghi",source);
            var model=GhiSymbols.forFile(file);
            model.complete(file,source.length());
            assertNotNull(model.resolve(file,source.indexOf("value :=")));
        }
    }
    public void testCompilerAgreementOnInferredValues() throws Exception {
        String compiler=System.getenv("GHI_TEST_COMPILER");
        if(compiler==null||compiler.isBlank())return;
        var work=com.intellij.openapi.util.io.FileUtil.createTempDirectory("ghi-semantics","",true);
        try {
            var root=work.toPath().toAbsolutePath().normalize();
            var path=root.resolve("main.ghi");
            String user="namespace main\nclass User { public name string }\n";
            String text="""
                namespace main
                func pair() (User, bool) { return User(), true }
                func first[T any](items []T) T { return items[0] }
                func main() {
                    user, ok := pair()
                    users := []User{user}
                    picked := ok ? first(users) : User()
                    item := match ok {
                        true => picked,
                        default => User(),
                    }
                    queue := make(chan User, 1)
                    queue <- item
                    select {
                        case event := <-queue:
                            if event != nil { println(event.name) }
                        default:
                            println(item.name)
                    }
                    cache := map[string]User{"key":item}
                    found, exists := cache["key"]
                    if exists && found != nil { println(found.name) }
                    for key, entry := range cache { println(key, entry.name) }
                }
                """;
            java.nio.file.Files.writeString(root.resolve("user.ghi"),user);
            java.nio.file.Files.writeString(path,text);
            var bytes=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String json=GhiTypeDocumentation.runProcess(new ProcessBuilder(compiler,"analyze","--json","--types",
                "--project",root.toString(),"--stdin","--filename",path.toString()).directory(work),
                bytes,()->true,java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            assertNotNull(json);
            String sha=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            myFixture.addFileToProject("user.ghi",user);
            var file=myFixture.configureByText("main.ghi",text);
            var model=GhiSymbols.forFile(file);
            var inference=new GhiInference(model);
            for(String use:java.util.List.of("ok ?","users)","picked,","item\n","queue:","event !=","cache {","found !=","exists &&","key, entry.name")){
                int offset=text.lastIndexOf(use);
                assertTrue(use,offset>=0);
                var symbol=model.symbolAt(file,offset);
                assertNotNull(use,symbol);
                var actual=inference.binding(symbol);
                assertNotNull(use,actual);
                String expected=GhiTypeDocumentation.typeAt(json,path,sha,text,offset);
                assertNotNull(use,expected);
                assertEquals(use,expected,actual.type());
            }
        } finally { com.intellij.openapi.util.io.FileUtil.delete(work); }
    }
}
