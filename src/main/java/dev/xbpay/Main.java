package dev.xbpay;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        if (!System.out.charset().newEncoder().canEncode('中')) {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
        }
        if (args.length > 0 && args[0].equals("demo")) {
            Demo.run();
            return;
        }
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        Server server = new Server(new App(SimClock.system()), port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.start();
        System.out.println("跨境支付编排演示：http://127.0.0.1:" + server.port());
    }
}
