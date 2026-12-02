package org.bbrun.interpreter;

import org.bbrun.BBRun;
import org.bbrun.config.ConfigLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Functions, setting fields, merging objects, ${...} in every string, and assert messages that are expressions. */
class LanguageFeaturesTest {

    @TempDir
    Path dir;

    private ExecutionResult run(String script, List<String> lines) throws IOException {
        String yaml = "defaultEnvironment: test\nenvironments:\n  test:\n    resources:\n      shop: { type: mock }\n";
        BBRun bbrun = BBRun.builder().withConfig(ConfigLoader.parse(yaml, dir)).withEnvironment("test").build();
        Path file = dir.resolve("scenario.bbrun");
        Files.writeString(file, script);
        return bbrun.execute(file, (level, message) -> lines.add(level + " " + message));
    }

    private ExecutionResult run(String script) throws IOException {
        return run(script, new ArrayList<>());
    }

    @Test
    void aFunctionTakesParametersAndReturnsAValue() throws IOException {
        ExecutionResult r = run("""
                // called before it is declared: a script's functions are known from its start
                assert total([{"price": 2, "qty": 3}, {"price": 5, "qty": 1}]) == 11

                function total(lines) {
                    let sum = 0
                    for line in lines {
                        let sum = sum + line.price * line.qty
                    }
                    return sum
                }

                function factorial(n) {
                    if n <= 1 {
                        return 1
                    }
                    return n * factorial(n - 1)
                }
                assert factorial(5) == 120

                function nothing() {
                    let x = 1
                }
                assert nothing() == null
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aFunctionsVariablesAreItsOwnAndItReadsTheScripts() throws IOException {
        ExecutionResult r = run("""
                let base = "/orders"
                let sum = "the script's"
                function orderPath(id) {
                    let sum = "the function's"
                    return base + "/" + id
                }
                assert orderPath("o1") == "/orders/o1"
                assert sum == "the script's" : "a function's let stays in it"
                assert id == null : "nor do its parameters leak"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aCallInsideAFunctionSetsTheScriptsResponse() throws IOException {
        ExecutionResult r = run("""
                function createOrder(total) {
                    shop.post("/orders", {"total": total})
                    assert response.status == 201
                    return response.body.id
                }
                let id = createOrder(30)
                assert response.status == 201
                assert response.body.total == 30
                assert id == response.body.id
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aFunctionInAnIncludedFileIsTheScripts() throws IOException {
        Files.writeString(dir.resolve("_helpers.bbrun"), """
                function greet(name) {
                    return "Hello, " + name
                }
                """);
        ExecutionResult r = run("""
                include "_helpers.bbrun"
                assert greet("Ana") == "Hello, Ana"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aFunctionCalledWithTheWrongNumberOfArgumentsSaysSo() throws IOException {
        ExecutionResult r = run("""
                function pair(a, b) {
                    return [a, b]
                }
                pair(1)
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("pair(a, b) takes 2 arguments, not 1 (line 4)"), r.errorMessage());

        r = run("""
                function forever(n) {
                    return forever(n + 1)
                }
                forever(1)
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("does one call itself without end?"), r.errorMessage());
    }

    @Test
    void aFieldOrItemIsSet() throws IOException {
        ExecutionResult r = run("""
                let order = {"status": "new", "items": [{"sku": "a", "qty": 1}]}
                order.status = "paid"
                order.items[0].qty = 3
                order.items[1] = {"sku": "b", "qty": 1}
                order["note"] = "gift"
                order.address = {}
                order.address.city = "Berlin"
                assert order == {"status": "paid", "items": [{"sku": "a", "qty": 3}, {"sku": "b", "qty": 1}], "note": "gift", "address": {"city": "Berlin"}}
                let count = 1
                count = count + 1
                assert count == 2
                shop.post("/orders", {"total": 5})
                response.body.total = 6
                assert response.body.total == 6
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void settingWhatIsNotThereSaysWhy() throws IOException {
        ExecutionResult r = run("""
                order.status = "paid"
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("there is no variable order (let order = {...} first)"), r.errorMessage());

        r = run("""
                let order = {}
                order.address.city = "Berlin"
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("order.address is null"), r.errorMessage());

        r = run("""
                let items = [1]
                items[3] = 4
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("items has 1 item; set an index up to 1"), r.errorMessage());

        r = run("""
                shop.post("/orders", {"total": 5})
                response.status = 200
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("a response cannot change"), r.errorMessage());
    }

    @Test
    void objectsMergeWithPlus() throws IOException {
        ExecutionResult r = run("""
                let base = {"currency": "EUR", "amount": 100}
                let order = base + {"amount": 250, "note": "x"}
                assert order == {"currency": "EUR", "amount": 250, "note": "x"}
                assert base.amount == 100 : "the left object is not changed"
                let copy = base + {}
                copy.amount = 1
                assert base.amount == 100
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void everyStringFillsItsExpressions() throws IOException {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = run("""
                let id = "o1"
                let n = 2
                let path = "/orders/${id}"
                assert path == "/orders/o1"
                assert "${n + 1} items" == "3 items"
                assert "${[1, 2]}|${{'a': 1}}|${null}|${true}" == '[1,2]|{"a":1}||true'
                assert "${toJson({'a': '}'})}" == '{"a":"}"}' : "a brace inside a string of the expression"
                assert "\\${id}" == "$" + "{id}" : "a backslash keeps it as written"
                let order = {"items": [{"id": "x"}]}
                assert "first ${order.items[0].id}, ${order.items.length} in all" == "first x, 1 in all"
                print "order ${id} has ${n} lines"
                """, lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertTrue(lines.contains("INFO order o1 has 2 lines"), lines.toString());
    }

    @Test
    void anAssertsMessageIsAnExpression() throws IOException {
        ExecutionResult r = run("""
                let count = 3
                assert count == 4 : "expected 4 orders, found " + count
                """);
        assertFalse(r.isSuccess());
        assertEquals("expected 4 orders, found 3", r.reason());
        assertTrue(r.errorMessage().contains("expected 4 orders, found 3 (line 2: count == 4)"), r.errorMessage());

        List<String> lines = new ArrayList<>();
        r = run("""
                let left = 2
                warn left == 0 : "${left} left in the queue"
                assert left == 2 : "never evaluated: " + undefinedFunction()
                """, lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertTrue(lines.contains("WARN 2 left in the queue"), lines.toString());
    }

    @Test
    void aResourceIsAValueAFunctionCanCall() throws IOException {
        ExecutionResult r = run("""
                function createOrder(api, total) {
                    api.post("/orders", {"total": total})
                    return response.body.id
                }
                let id = createOrder(shop, 30)
                assert response.status == 201
                assert response.body.total == 30
                assert id == response.body.id

                let api = shop
                api.post("/orders", {"total": 5})
                assert response.body.total == 5
                post {"total": 7} to api."/orders"
                assert response.body.total == 7
                assert shop != null and api == shop
                assert "calls go to ${api}" == "calls go to shop"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void andAndOrStopAtTheLeftSideWhenItDecides() throws IOException {
        ExecutionResult r = run("""
                let summary = null
                assert summary == null or summary.contains("timeout")
                assert not (summary != null and summary.contains("timeout"))
                let ok = summary == null or undefinedFunction()
                assert ok
                if summary != null and summary.length() > 3 {
                    abort "never reached"
                }
                let summary = "a timeout"
                assert summary == null or summary.contains("timeout")
                assert summary != null and summary.contains("timeout")
                """);
        assertTrue(r.isSuccess(), r.errorMessage());

        r = run("""
                let summary = null
                assert summary != null or summary.contains("timeout")
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("No method contains() on null"), r.errorMessage());
    }

    @Test
    void statusAndHeaderAreNamesOutsideTheirStatements() throws IOException {
        ExecutionResult r = run("""
                let seen = []
                for status in [200, 201] {
                    let seen = seen + [status]
                }
                assert seen == [200, 201]
                let header = "x-trace"
                header = header + "-id"
                assert header == "x-trace-id"
                function check(status, header) {
                    return "${header}: ${status}"
                }
                assert check(404, "a") == "a: 404"
                let status = {"code": 3}
                status.code = 4
                assert status.code == 4
                shop.post("/orders", {"total": 1})
                assert response.status == 201
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aReservedWordWhereANameGoesIsNamed() throws IOException {
        RuntimeException e = assertThrows(RuntimeException.class, () -> run("""
                for get in [1, 2] {
                    print "x"
                }
                """));
        assertTrue(e.getMessage().contains("Line 1:4 no viable alternative at input 'forget' ('get' is a reserved word"), e.getMessage());

        e = assertThrows(RuntimeException.class, () -> run("let in = 3\n"));
        assertTrue(e.getMessage().contains("'in' is a reserved word"), e.getMessage());

        e = assertThrows(RuntimeException.class, () -> run("assert 1 == 1 else\n"));
        assertFalse(e.getMessage().contains("reserved word"), "only where a name goes: " + e.getMessage());
    }

    @Test
    void aListHasContainsIndexOfAndLength() throws IOException {
        ExecutionResult r = run("""
                let names = ["ana", "bo"]
                assert names.contains("bo")
                assert not names.contains("cy")
                assert names.indexOf("bo") == 1
                assert names.indexOf("cy") == -1
                assert [1, 2].contains(2.0) : "compares as == does"
                assert [{"id": 1}].contains({"id": 1})
                assert names.length() == 2 and names.size() == 2
                """);
        assertTrue(r.isSuccess(), r.errorMessage());

        r = run("""
                let names = ["ana"]
                names.join(",")
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("No method join() on a list at line 2"), r.errorMessage());
    }
}
