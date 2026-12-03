import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Generates the Exercise 12 join-order benchmark data: one dimension table and two fact tables
 * that both carry a foreign key into it.
 *
 * Usage: java benchmark/GenerateJoinBench.java <customers> <rowsPerCustomer> <cities> <seed> <outDir>
 *
 * customers.csv  : c_name (unique), c_city (assigned round-robin, so a city filter keeps exactly
 *                  customers/cities rows)
 * orders.csv     : o_orderkey, o_custname, o_quantity   (customers * rowsPerCustomer rows)
 * shipments.csv  : s_shipkey, s_custname, s_weight      (customers * rowsPerCustomer rows)
 *
 * Every customer appears exactly rowsPerCustomer times in each fact table. The foreign keys are
 * shuffled with the given seed, so the output is identical on every machine
 * (java.util.Random is fully specified).
 */
public class GenerateJoinBench {

    public static void main(String[] args) throws IOException {
        if (args.length != 5) {
            System.err.println("usage: java GenerateJoinBench.java <customers> <rowsPerCustomer> "
                    + "<cities> <seed> <outDir>");
            System.exit(2);
        }
        int customers = Integer.parseInt(args[0]);
        int perCustomer = Integer.parseInt(args[1]);
        int cities = Integer.parseInt(args[2]);
        long seed = Long.parseLong(args[3]);
        Path out = Path.of(args[4]);
        if (customers % cities != 0) {
            System.err.println("customers must be a multiple of cities, so every city has the same size");
            System.exit(2);
        }
        Files.createDirectories(out);
        Random random = new Random(seed);

        try (BufferedWriter w = Files.newBufferedWriter(out.resolve("customers.csv"))) {
            for (int i = 0; i < customers; i++) {
                w.write(name(i) + "," + city(i % cities) + "\n");
            }
        }
        writeFact(out.resolve("orders.csv"), customers, perCustomer, random, false);
        writeFact(out.resolve("shipments.csv"), customers, perCustomer, random, true);
    }

    private static void writeFact(Path file, int customers, int perCustomer, Random random,
                                  boolean weight) throws IOException {
        List<Integer> keys = new ArrayList<>(customers * perCustomer);
        for (int c = 0; c < customers; c++) {
            for (int k = 0; k < perCustomer; k++) {
                keys.add(c);
            }
        }
        Collections.shuffle(keys, random);
        try (BufferedWriter w = Files.newBufferedWriter(file)) {
            for (int row = 0; row < keys.size(); row++) {
                String third = weight
                        ? Double.toString(Math.round(random.nextDouble() * 10_000) / 100.0)
                        : Integer.toString(1 + random.nextInt(10));
                w.write((row + 1) + "," + name(keys.get(row)) + "," + third + "\n");
            }
        }
    }

    private static String name(int i) {
        return String.format(Locale.ROOT, "cust%05d", i);
    }

    private static String city(int i) {
        return String.format(Locale.ROOT, "city%03d", i);
    }
}
