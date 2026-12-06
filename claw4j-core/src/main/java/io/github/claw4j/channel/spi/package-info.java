/**
 * 通道 SPI：任何一个通道实现都要遵守的契约。
 *
 * <p>本包所在的模块（{@code claw4j-core}）是零框架的：编译期只有 slf4j 一条依赖。这条边界不靠自觉：
 * 飞书 SDK 在 {@code claw4j-channel} 里，那个模块依赖本模块，依赖方向写反就编译不过；而「有人在 pom 里
 * 加了 Spring」由 validate 阶段的 enforcer 当场拦下。
 *
 * <p>所以接一个新通道时依赖本模块就够了：拿到的是这里的契约与 {@code channel.kernel} 的入站编排，
 * classpath 里不会出现 {@code com.larksuite.oapi}。
 *
 * <p>本包的编译期边界由 {@code CoreBoundariesTest} 校验：不允许出现任何具体平台 SDK 的 import（SPI 必须
 * 对所有平台中立，否则加一个通道就得改契约），只允许依赖 domain，不允许依赖 agent——通道不知道回答是
 * 怎么算出来的。
 */
package io.github.claw4j.channel.spi;
