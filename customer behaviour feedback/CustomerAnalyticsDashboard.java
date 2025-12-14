import com.mongodb.client.*;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.InsertManyOptions;
import org.bson.Document;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * CustomerAnalyticsDashboard
 *
 * Single-file demo: Java + DSA + MongoDB
 *
 * Usage:
 *  - Add MongoDB Java sync driver to your project (Maven or jar).
 *  - Replace MONGO_URI with your MongoDB connection string.
 *  - Run: javac CustomerAnalyticsDashboard.java && java -cp .:path/to/mongodb-driver-sync.jar CustomerAnalyticsDashboard
 *
 * Note: this is an educational demo — adapt for production (error handling, batching, indexes).
 */
public class CustomerAnalyticsDashboard {
    // TODO: set your MongoDB connection string (URI)
    private static final String MONGO_URI = "mongodb://localhost:27017";
    private static final String DB_NAME = "analytics_demo";
    private static final String COLLECTION = "events";

    private final MongoClient client;
    private final MongoDatabase database;
    private final MongoCollection<Document> eventsCol;

    public CustomerAnalyticsDashboard() {
        client = MongoClients.create(MONGO_URI);
        database = client.getDatabase(DB_NAME);
        eventsCol = database.getCollection(COLLECTION);
    }

    public static void main(String[] args) {
        CustomerAnalyticsDashboard app = new CustomerAnalyticsDashboard();
        try {
            app.seedSampleEventsIfEmpty();
            List<Event> events = app.loadEvents();
            DashboardMetrics metrics = app.computeMetrics(events);
            app.printDashboard(metrics);
        } finally {
            app.close();
        }
    }

    private void close() {
        client.close();
    }

    // -------------------------
    // Data model (in-memory)
    // -------------------------
    static class Event {
        String customerId;
        String eventType; // view, add_to_cart, purchase
        String productId;
        double amount; // amount for purchase, 0 otherwise
        Instant timestamp;

        Event(String customerId, String eventType, String productId, double amount, Instant timestamp) {
            this.customerId = customerId;
            this.eventType = eventType;
            this.productId = productId;
            this.amount = amount;
            this.timestamp = timestamp;
        }
    }

    static class CustomerRFM {
        String customerId;
        Instant lastSeen;
        int frequency;
        double monetary;

        CustomerRFM(String customerId) {
            this.customerId = customerId;
            this.frequency = 0;
            this.monetary = 0.0;
            this.lastSeen = Instant.EPOCH;
        }
    }

    static class DashboardMetrics {
        int totalEvents;
        int totalCustomers;
        Map<String, Integer> eventsPerCustomer;
        List<Map.Entry<String, Integer>> topProductsByPurchases;
        List<CustomerRFM> rfmList;
        List<String> recentActiveCustomers; // last 30 days
    }

    // -------------------------
    // DB helpers
    // -------------------------
    private void seedSampleEventsIfEmpty() {
        long count = eventsCol.countDocuments();
        if (count > 0) return;

        System.out.println("Seeding sample events into MongoDB (demo data)...");
        List<Document> docs = new ArrayList<>();

        // simple synthetic customers and events across last 90 days
        String[] customers = {"custA","custB","custC","custD","custE","custF","custG"};
        String[] products = {"prod-101","prod-102","prod-103","prod-201","prod-202","prod-301"};

        Random rnd = new Random(42);
        Instant now = Instant.now();

        for (int dayOffset = 0; dayOffset < 90; dayOffset++) {
            int eventsToday = 3 + rnd.nextInt(6);
            for (int e = 0; e < eventsToday; e++) {
                String cust = customers[rnd.nextInt(customers.length)];
                String product = products[rnd.nextInt(products.length)];
                String type;
                double amount = 0.0;
                int chance = rnd.nextInt(100);
                if (chance < 10) {
                    type = "purchase";
                    amount = 50 + rnd.nextInt(450); // 50..500
                } else if (chance < 30) {
                    type = "add_to_cart";
                } else {
                    type = "view";
                }
                Instant ts = now.minus(Duration.ofDays(dayOffset)).minusSeconds(rnd.nextInt(86400));
                Document d = new Document("customerId", cust)
                        .append("eventType", type)
                        .append("productId", product)
                        .append("amount", amount)
                        .append("ts", Date.from(ts));
                docs.add(d);
            }
        }

        eventsCol.insertMany(docs, new InsertManyOptions().ordered(false));
        System.out.println("Inserted " + docs.size() + " sample events.");
    }

    private List<Event> loadEvents() {
        List<Event> list = new ArrayList<>();
        FindIterable<Document> cur = eventsCol.find();
        for (Document d : cur) {
            String cust = d.getString("customerId");
            String type = d.getString("eventType");
            String product = d.getString("productId");
            double amount = d.getDouble("amount") == null ? 0.0 : d.getDouble("amount");
            Date dt = d.getDate("ts");
            Instant ts = dt == null ? Instant.EPOCH : dt.toInstant();
            list.add(new Event(cust, type, product, amount, ts));
        }
        return list;
    }

    // -------------------------
    // Analytics computations (uses DSA: HashMaps, PriorityQueue, sorting)
    // -------------------------
    private DashboardMetrics computeMetrics(List<Event> events) {
        DashboardMetrics m = new DashboardMetrics();
        m.totalEvents = events.size();

        // events per customer
        Map<String, Integer> eventsPerCustomer = new HashMap<>();
        // purchases per product
        Map<String, Integer> purchasesPerProduct = new HashMap<>();
        // RFM intermediate map
        Map<String, CustomerRFM> rfmMap = new HashMap<>();

        Instant now = Instant.now();
        for (Event e : events) {
            // count events per customer
            eventsPerCustomer.merge(e.customerId, 1, Integer::sum);

            // purchases per product
            if ("purchase".equalsIgnoreCase(e.eventType)) {
                purchasesPerProduct.merge(e.productId, 1, Integer::sum);
            }

            // RFM: frequency & monetary & recency
            rfmMap.computeIfAbsent(e.customerId, CustomerRFM::new);
            CustomerRFM rfm = rfmMap.get(e.customerId);
            rfm.frequency++;
            rfm.monetary += e.amount;
            if (e.timestamp.isAfter(rfm.lastSeen)) {
                rfm.lastSeen = e.timestamp;
            }
        }

        // Top products by purchases: use PriorityQueue (max-heap simulated by comparing counts)
        PriorityQueue<Map.Entry<String,Integer>> pq = new PriorityQueue<>(
                Comparator.comparingInt(Map.Entry::getValue)
        );
        for (Map.Entry<String,Integer> ent : purchasesPerProduct.entrySet()) {
            pq.offer(ent);
            if (pq.size() > 10) pq.poll(); // keep top 10 in min-heap -> after finished we extract and reverse
        }
        List<Map.Entry<String,Integer>> topProducts = new ArrayList<>();
        while (!pq.isEmpty()) topProducts.add(pq.poll());
        Collections.reverse(topProducts); // largest first

        // Convert rfmMap to list and sort by recency (most recent first)
        List<CustomerRFM> rfmList = new ArrayList<>(rfmMap.values());
        rfmList.sort(Comparator.comparing((CustomerRFM c) -> c.lastSeen).reversed());

        // recent active customers (last 30 days)
        List<String> recentActive = rfmList.stream()
                .filter(c -> c.lastSeen.isAfter(now.minus(Duration.ofDays(30))))
                .map(c -> c.customerId)
                .collect(Collectors.toList());

        m.eventsPerCustomer = eventsPerCustomer;
        m.topProductsByPurchases = topProducts;
        m.rfmList = rfmList;
        m.totalCustomers = eventsPerCustomer.size();
        m.recentActiveCustomers = recentActive;

        return m;
    }

    // -------------------------
    // Print dashboard to console
    // -------------------------
    private void printDashboard(DashboardMetrics m) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
        System.out.println("\n=== CUSTOMER BEHAVIOR ANALYTICS DASHBOARD ===");
        System.out.println("DB: " + DB_NAME + "  Collection: " + COLLECTION);
        System.out.println("Snapshot time: " + fmt.format(Instant.now()));
        System.out.println("---------------------------------------------");
        System.out.println("Total events : " + m.totalEvents);
        System.out.println("Total customers : " + m.totalCustomers);
        System.out.println("Active in last 30 days : " + m.recentActiveCustomers.size());
        System.out.println();

        System.out.println("Top products by purchases:");
        if (m.topProductsByPurchases.isEmpty()) {
            System.out.println("  (no purchases found)");
        } else {
            int rank = 1;
            for (Map.Entry<String,Integer> e : m.topProductsByPurchases) {
                System.out.printf("  %2d. %-12s  purchases=%d%n", rank++, e.getKey(), e.getValue());
            }
        }
        System.out.println();

        System.out.println("Top 10 customers by activity (events):");
        // sort event-per-customer entries by value desc and print top 10
        m.eventsPerCustomer.entrySet().stream()
                .sorted(Map.Entry.<String,Integer>comparingByValue().reversed())
                .limit(10)
                .forEach(e -> System.out.printf("  %s -> events=%d%n", e.getKey(), e.getValue()));
        System.out.println();

        System.out.println("RFM summary (recent first):");
        System.out.printf("  %-10s %-20s %-10s %-10s%n", "Customer", "LastSeen", "Frequency", "Monetary");
        int shown = 0;
        for (CustomerRFM r : m.rfmList) {
            if (shown++ >= 20) break; // show up to 20 rows
            String last = r.lastSeen.equals(Instant.EPOCH) ? "N/A" : fmt.format(r.lastSeen);
            System.out.printf("  %-10s %-20s %-10d %-10.2f%n", r.customerId, last, r.frequency, r.monetary);
        }
        System.out.println();

        System.out.println("Recent Active Customers (last 30 days):");
        if (m.recentActiveCustomers.isEmpty()) {
            System.out.println("  (none)");
        } else {
            System.out.println("  " + String.join(", ", m.recentActiveCustomers));
        }
        System.out.println("---------------------------------------------");
        System.out.println("Notes: This demo uses in-memory DSA (HashMap, PriorityQueue, sorting).");
    }
}
