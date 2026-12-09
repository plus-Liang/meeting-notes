package com.meetingnotes.model;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

import java.io.IOException;
import java.math.BigDecimal;

/**
 * 金额序列化：8 位小数、纯定点数字（JSON number，不是字符串）。
 *
 * <p>只用 Jackson 默认的 BigDecimal 输出时，0 与极小金额会变成 {@code 0E-8} / {@code 1E-8}
 * （BigDecimal 的 adjusted exponent 规则），与卡面「金额保留 8 位小数」的读法不一致；
 * 这里显式按 {@link Money#round} 后 {@code toPlainString()} 写出。
 */
public final class MoneySerializer extends JsonSerializer<BigDecimal> {

    @Override
    public void serialize(BigDecimal value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        gen.writeNumber(Money.round(value).toPlainString());
    }
}
