package org.bbrun.cli;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * {@code bbrun init [folder]}: writes a starter project that runs at once, with nothing
 * else to start: the configuration, one scenario and the mock it calls. These are the
 * files of {@code examples/quickstart} and of the guide on bbrun.org. A file that is
 * already there is never replaced.
 */
@Command(name = "init", description = "Write a starter project that runs at once: bbrun.yaml, checkout.bbrun and a mock for the service it calls")
public class InitCommand implements Callable<Integer> {

    @Parameters(index = "0", arity = "0..1", description = "The folder to write into, made when it is not there (default: the current folder)")
    Path folder = Path.of("");

    @Option(names = { "--no-color" }, description = "Accepted for consistency; init prints no colours")
    boolean noColor;

    static final String CONFIG = """
            defaultEnvironment: local

            environments:
              local:                      # nothing to start: the shop is mocked
                resources:
                  shopApi:
                    type: mock

              test:                       # the real service
                resources:
                  shopApi:
                    baseUrl: "${SHOP_URL:-http://127.0.0.1:8080}"
                    headers:
                      X-Customer-Id: customer-alice
            """;

    static final String MOCK = """
            routes:
              - method: get
                path: /products/{id}
                expr: '{ "id": params.id, "name": "Travel mug", "unitPrice": 12.5, "currency": "EUR" }'

              - method: post
                path: /orders
                status: 201
                expr: >-
                  {
                    "id": "ord_" + randomString(6),
                    "productId": body.productId,
                    "quantity": body.quantity,
                    "total": 12.5 * body.quantity,
                    "status": "confirmed"
                  }

              - method: get
                path: /orders/{id}
                expr: '{ "id": params.id, "status": "confirmed" }'
            """;

    static final String SCRIPT = """
            goal "A customer buys two travel mugs and finds the order afterwards"

            step "Look at the product" {
                shopApi.get("/products/P100")
                assert response.status == 200      // every call puts its answer in `response`
                let product = response.body        // keep what you need: the next call replaces it
                assert product.unitPrice > 0 : "a product has a price"
            }

            step "Place the order" {
                shopApi.post("/orders", { "productId": product.id, "quantity": 2 })
                assert response.status == 201
                let order = response.body
                assert order.total == product.unitPrice * 2
            }

            step "Find it again" {
                shopApi.get("/orders/${order.id}")
                assert response.status == 200
                assert response.body.status == "confirmed"
            }
            """;

    /** The files written, by path inside the folder. */
    static Map<String, String> files() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("bbrun.yaml", CONFIG);
        files.put("checkout.bbrun", SCRIPT);
        files.put("mocks/shopApi.yaml", MOCK);
        return files;
    }

    @Override
    public Integer call() {
        Map<String, String> files = files();
        try {
            for (String name : files.keySet()) {
                if (Files.exists(folder.resolve(name))) {
                    System.err.println("✖ " + folder.resolve(name) + " is already there: nothing was written");
                    return 1;
                }
            }
            for (Map.Entry<String, String> file : files.entrySet()) {
                Path target = folder.resolve(file.getKey());
                if (target.getParent() != null) Files.createDirectories(target.getParent());
                Files.writeString(target, file.getValue());
                System.out.println("  wrote " + target);
            }
        } catch (IOException e) {
            System.err.println("✖ Cannot write the project: " + e.getMessage());
            return 1;
        }
        String where = folder.toString().isEmpty() ? "" : "cd " + folder + " && ";
        System.out.println();
        System.out.println("Run it:  " + where + "bbrun checkout.bbrun");
        return 0;
    }
}
