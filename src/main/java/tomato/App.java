package tomato;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.*;
import tomato.api.Router;
import tomato.api.Routes;
import tomato.auth.AuthService;
import tomato.auth.Jwt;
import tomato.core.*;
import tomato.dispatch.DispatchService;
import tomato.dispatch.DispatchWorker;
import tomato.orders.OrderService;
import tomato.payments.PaymentService;
import tomato.riders.*;
import tomato.support.*;
import tomato.tracking.EtaService;
import tomato.tracking.TrackingHub;

/** Wires the modules together and owns their lifecycle. */
public final class App implements AutoCloseable {
    public final Config config;
    public final Db db;
    public final LocationStore locations;
    public final TrackingHub hub;
    public final EtaService eta;
    public final OrderService orders;
    public final DispatchService dispatch;
    public final PaymentService payments;
    public final SupportService support;
    public final AuthService auth;
    private final DispatchWorker worker;
    private final HttpServer server;
    private final ExecutorService requests = Executors.newFixedThreadPool(64);
    private final ScheduledExecutorService housekeeping = Executors.newSingleThreadScheduledExecutor();

    public App(Config config) throws Exception {
        this.config = config;
        System.setProperty("sun.net.httpserver.nodelay", "true");
        db = new Db(config);
        locations = config.redisUrl.isEmpty()
                ? new MemoryLocationStore(config.riderStaleMs, config.defaultSpeedKmh)
                : new RedisLocationStore(config.redisUrl, config.riderStaleMs, config.defaultSpeedKmh);
        Jwt jwt = new Jwt(config.jwtSecret);
        auth = new AuthService(db, jwt);
        hub = new TrackingHub(db);
        eta = new EtaService(db, config, locations);
        orders = new OrderService(db, config, eta, hub);
        dispatch = new DispatchService(db, config, locations, hub);
        payments = new PaymentService(db, config, hub);
        support = new SupportService(db, orders, new DelayClassifier(locations), new LlmClient(config));
        worker = new DispatchWorker(db, dispatch, locations);

        Router router = new Router(jwt, config.rateLimit);
        Routes.register(router, this);
        server = HttpServer.create(new InetSocketAddress(config.port), 1024);
        server.createContext("/", router);
        server.setExecutor(requests);
    }

    public void start() {
        auth.seedAdmin(config.adminEmail, config.adminPassword);
        hub.start(eta, orders::view);
        worker.start();
        server.start();
        housekeeping.scheduleWithFixedDelay(() -> {
            try {
                locations.evictStale(System.currentTimeMillis());
            } catch (RuntimeException e) {
                System.err.println("Offline sweep failed: " + e);
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /** Counts that should always be zero if dispatch is correct, plus totals. */
    public Object stats() {
        return db.tx(t -> Json.obj(
                "orders_by_status", t.query("SELECT status, COUNT(*) AS n FROM orders GROUP BY status"),
                "riders_online", locations.onlineCount(System.currentTimeMillis()),
                "queued_dispatch_jobs", t.query("SELECT COUNT(*) AS n FROM dispatch_jobs").get(0).num("n"),
                "orders_with_two_accepted_offers", t.query("SELECT COUNT(*) AS n FROM (SELECT order_id FROM offers"
                        + " WHERE status = 'ACCEPTED' GROUP BY order_id HAVING COUNT(*) > 1) x").get(0).num("n"),
                "riders_over_capacity", t.query("SELECT COUNT(*) AS n FROM riders r WHERE (SELECT COUNT(*) FROM orders o"
                        + " WHERE o.rider_id = r.user_id AND o.status IN ('READY','PICKED_UP')) > r.capacity").get(0).num("n")));
    }

    @Override
    public void close() {
        server.stop(0);
        worker.close();
        hub.close();
        housekeeping.shutdownNow();
        requests.shutdownNow();
        db.close();
    }

    public static void main(String[] args) throws Exception {
        Config config = new Config(System.getenv());
        App app = new App(config);
        app.start();
        Runtime.getRuntime().addShutdownHook(new Thread(app::close));
        System.out.println("Tomato Live is running on http://localhost:" + app.port() + "   API docs: /docs");
    }
}
