package dubbox.e3.greet;

import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

/** E3：以 tri 协议暴露存量 Dubbo 服务（无注册中心，直连端口）。 */
public class TriGreeterServer {
    public static void main(String[] args) throws Exception {
        long t0 = System.currentTimeMillis();
        int port = Integer.parseInt(System.getProperty("port", "50071"));
        ServiceConfig<Greeter> service = new ServiceConfig<>();
        service.setInterface(Greeter.class);
        service.setRef(new GreeterImpl());

        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        bootstrap.application(new ApplicationConfig("e3-dubbo-tri-server"))
                .protocol(new ProtocolConfig(CommonConstants.TRIPLE, port))
                .service(service)
                .start();
        // 注意：DubboBootstrap.await() 是阻塞到停机（Condition.await）的，不能写在 READY 之前；
        // 正确顺序是 start() → 打印 READY → 再用 await() 挂住主线程。
        System.out.println("READY dubbo-tri port=" + port + " in_ms=" + (System.currentTimeMillis() - t0));
        System.out.flush();
        bootstrap.await();
    }
}
