package cn.net.pap.example.portsadapters;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 端口与适配器（六边形架构）最小示例。
 *
 * <p>只有 4 个业务包，各自一个角色：</p>
 * <ul>
 *   <li>{@code domain}：实体、值对象、业务异常——规则所在地；</li>
 *   <li>{@code port}：入站端口（能被怎么用）+ 出站端口（需要外部提供什么）；</li>
 *   <li>{@code application}：用例编排，只依赖端口；</li>
 *   <li>{@code adapter}：HTTP 入口与内存存储实现，技术细节全在这里。</li>
 * </ul>
 */
@SpringBootApplication
public class Pap4jBoot3ExamplePortsAdaptersApplication {

    /**
     * 应用入口。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(Pap4jBoot3ExamplePortsAdaptersApplication.class, args);
    }
}
