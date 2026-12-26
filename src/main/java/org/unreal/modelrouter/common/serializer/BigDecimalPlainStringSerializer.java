/*
 * Copyright (c) 2025 JAiRouter Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.unreal.modelrouter.common.serializer;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdScalarSerializer;

import java.math.BigDecimal;

/**
 * 把 {@link BigDecimal} 输出为普通十进制 JSON 字符串，避免浏览器解析 JSON 数字时丢失精度。
 *
 * <p>不使用 {@code ToStringSerializer}：它调用 {@link BigDecimal#toString()}，对小数位很小的值
 * 会输出科学计数法（例如 {@code 0.00000001} 变成 {@code 1E-8}），而配置表单与展示都按普通
 * 十进制字符串读取。{@link BigDecimal#toPlainString()} 同时保留了全部有效位。</p>
 */
public class BigDecimalPlainStringSerializer extends StdScalarSerializer<BigDecimal> {

    public BigDecimalPlainStringSerializer() {
        super(BigDecimal.class);
    }

    @Override
    public void serialize(BigDecimal value, JsonGenerator gen, SerializationContext ctxt) throws JacksonException {
        gen.writeString(value.toPlainString());
    }
}
