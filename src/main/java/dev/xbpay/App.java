package dev.xbpay;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 装配演示环境：两个虚构客户、六条模拟通道。 */
public final class App implements AutoCloseable {
    public static final String COMPANY = "C001";
    public static final String PERSON = "P001";
    public final Db db = Db.inMemory();
    public final SimClock clock;
    public final Map<String, SimulatedChannel> channels = new LinkedHashMap<>();
    public final PaymentService service;

    public App(SimClock clock) {
        this.clock = clock;
        for (ChannelSpec s : ChannelSpec.catalog()) channels.put(s.id(), new SimulatedChannel(s, clock));
        service = new PaymentService(db, clock, List.copyOf(channels.values()));
        service.openCustomer(COMPANY, "华辰进出口有限公司（虚构）", "HUACHEN IMPORT EXPORT CO LTD", true, "Shanghai", "310000000088", "2000000.00");
        service.openCustomer(PERSON, "李明（虚构）", "LI MING", false, "Shenzhen", "440000000066", "60000.00");
    }

    public SimulatedChannel channel(String id) {
        SimulatedChannel c = channels.get(id);
        if (c == null) throw new AppException("通道不存在");
        return c;
    }

    @Override
    public void close() {
        db.close();
    }
}
