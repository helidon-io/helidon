/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.helidon.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Base64;
import java.util.Set;

class JsonValueParser extends JsonParserBase {

    private JsonValue[] values = new JsonValue[100];
    private JsonValue[] replay = new JsonValue[10];
    private JsonValue current;
    private int index = 0;

    private boolean replayMarked = false;
    private int replayIndex = replay.length - 1;

    JsonValueParser(JsonValue jsonValue) {
        this.current = jsonValue;
        values[0] = JsonNoopValue.INSTANCE;
    }

    @Override
    public boolean hasNext() {
        if (current != null) {
            if (current.type() == JsonValueType.OBJECT || current.type() == JsonValueType.ARRAY) {
                return true;
            }
        }
        return index - 1 >= 0;
    }

    @Override
    public byte nextToken() {
        if (current != null) {
            if (current.type() == JsonValueType.OBJECT) {
                JsonObject object = current.asObject();
                Set<JsonString> keys = object.keys();
                //We need to calculate how many values we need to add + how many commas
                //key size needs to be multiplied by 4, because for every key, nad value we will add : and , (-1 for the last
                // object)
                int size = (keys.size() * 4) - 1;
                ensureCapacity(size + 1);
                if (index > 0 || values[index] != JsonNoopValue.INSTANCE) {
                    //We are having some values before this one. index need to be raised to prevet overwriting.
                    index++;
                }
                if (keys.isEmpty()) {
                    values[index] = JsonControlValue.OBJECT_END;
                } else {
                    values[index++] = JsonControlValue.OBJECT_END;
                    for (JsonString key : keys) {
                        values[index + --size] = key;
                        values[index + --size] = JsonControlValue.COLON;
                        values[index + --size] = object.value(key.value(), JsonNull.instance());
                        if (size > 0) {
                            values[index + --size] = JsonControlValue.COMMA;
                        }
                    }
                    index += (keys.size() * 4) - 2;
                }
            } else if (current.type() == JsonValueType.ARRAY) {
                JsonArray array = current.asArray();
                //We need to calculate how many values we need to add + how many commas
                //value size needs to be multiplied by 2, because for every value we will add , (-1 for the last object)
                int size = (array.values().size() * 2) - 1;
                ensureCapacity(size + 1);
                if (index > 0 || values[index] != JsonNoopValue.INSTANCE) {
                    //We are having some values before this one. index need to be raised to prevet overwriting.
                    index++;
                }
                if (array.values().isEmpty()) {
                    values[index] = JsonControlValue.ARRAY_END;
                } else {
                    values[index++] = JsonControlValue.ARRAY_END;
                    for (JsonValue value : array.values()) {
                        values[index + --size] = value;
                        if (size > 0) {
                            values[index + --size] = JsonControlValue.COMMA;
                        }
                    }
                    index += (array.values().size() * 2) - 2;
                }
            }
        }
        if (index >= 0) {
            current = values[index];
            values[index--] = null;
            if (current == null) {
                throw new JsonException("No more JSON Values available");
            }
            if (replayMarked) {
                recordToReplayQueue();
            }
            return current.jsonStartChar();
        }
        throw new JsonException("No more JSON Values available");
    }

    private void recordToReplayQueue() {
        if (--replayIndex < 0) {
            int previousLength = replay.length;
            JsonValue[] newArray = new JsonValue[previousLength * 2];
            System.arraycopy(replay, 0, newArray, newArray.length - previousLength, previousLength);
            replay = newArray;
            replayIndex = newArray.length - previousLength - 1;
        }
        replay[replayIndex] = current;
    }

    void ensureCapacity(int capacity) {
        int required = Math.max(0, index) + capacity + 1;
        if (required > values.length) {
            int newLength = Math.max(values.length * 2, required);
            JsonValue[] newValues = new JsonValue[newLength];
            System.arraycopy(values, 0, newValues, 0, Math.max(0, index + 1));
            values = newValues;
        }
    }

    @Override
    public byte currentByte() {
        return current.jsonStartChar();
    }

    @Override
    public JsonValue readJsonValue() {
        return current;
    }

    @Override
    public JsonObject readJsonObject() {
        return current.asObject();
    }

    @Override
    public JsonArray readJsonArray() {
        return current.asArray();
    }

    @Override
    public JsonString readJsonString() {
        return current.asString();
    }

    @Override
    public JsonNumber readJsonNumber() {
        return current.asNumber();
    }

    @Override
    public String readString() {
        return current.asString().value();
    }

    @Override
    public int readStringAsHash() {
        return JsonParserArray.fnv1aHashUtf8(current.asString().value());
    }

    @Override
    public char readChar() {
        String value = current.asString().value();
        if (value.length() != 1) {
            throw createException("Expected a single character");
        }
        return value.charAt(0);
    }

    @Override
    public boolean readBoolean() {
        return current.asBoolean().value();
    }

    @Override
    public byte readByte() {
        throw new UnsupportedOperationException();
    }

    @Override
    public short readShort() {
        throw new UnsupportedOperationException();
    }

    @Override
    public int readInt() {
        return current.asNumber().intValue();
    }

    @Override
    public long readLong() {
        return current.asNumber().intValue();
    }

    @Override
    public float readFloat() {
        return (float) readDouble();
    }

    @Override
    public double readDouble() {
        if (current.type() == JsonValueType.STRING) {
            String value = current.asString().value();
            return switch (value) {
                case "NaN" -> Double.NaN;
                case "Infinity", "infinity" -> Double.POSITIVE_INFINITY;
                case "-Infinity", "-infinity" -> Double.NEGATIVE_INFINITY;
                default -> throw createException("Invalid double number");
            };
        }
        return current.asNumber().doubleValue();
    }

    @Override
    public BigInteger readBigInteger() {
        return current.asNumber().bigIntegerValue(this);
    }

    @Override
    public BigDecimal readBigDecimal() {
        return current.asNumber().bigDecimalValue();
    }

    @Override
    public byte[] readBinary() {
        String value = current.asString().value();
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw createException("Invalid Base64 value", e);
        }
    }

    @Override
    public boolean checkNull() {
        return current.type() == JsonValueType.NULL;
    }

    @Override
    public void skip() {
        if (current.type() == JsonValueType.OBJECT) {
            for (int i = index; i > -1; i--) {
                JsonValue value = values[i];
                values[i] = null;
                if (value == JsonNoopValue.INSTANCE) {
                    //This can happen when the very first value in the parser is the object and we skip it.
                    index = i;
                    current = JsonControlValue.OBJECT_END;
                    return;
                } else if (value == JsonControlValue.OBJECT_END) {
                    index = i;
                    current = value;
                    return;
                }
            }
            throw new JsonException("Invalid state while skipping JsonValue object.");
        } else if (current.type() == JsonValueType.ARRAY) {
            for (int i = index; i > -1; i--) {
                JsonValue value = values[i];
                values[i] = null;
                if (value == JsonNoopValue.INSTANCE) {
                    //This can happen when the very first value in the parser is the array and we skip it.
                    index = i;
                    current = JsonControlValue.ARRAY_END;
                    return;
                } else if (value == JsonControlValue.ARRAY_END) {
                    index = i;
                    current = value;
                    return;
                }
            }
            throw new JsonException("Invalid state while skipping JsonValue array.");
        } else if (index == 0) {
            index = -1;
            current = JsonNoopValue.INSTANCE;
        } else {
            nextToken();
        }
    }

    @Override
    public JsonException createException(String message) {
        return new JsonDecodingException(message);
    }

    @Override
    public JsonException createException(String message, Exception e) {
        return new JsonDecodingException(message, e);
    }

    @Override
    public void mark() {
        if (replayMarked) {
            throw new IllegalStateException("Parser has already been marked for replaying. "
                                                    + "Cant do it twice without consuming the mark with either "
                                                    + "clearMark or resetToMark methods.");
        }
        replayIndex = replay.length - 1;
        replayMarked = true;
        replay[replayIndex] = current;
    }

    @Override
    public void clearMark() {
        replayMarked = false;
    }

    @Override
    public void resetToMark() {
        if (replayMarked) {
            replayMarked = false;
            int amount = replay.length - replayIndex;
            ensureCapacity(amount + 1);
            int from = index;
            boolean hadNext = hasNext();
            if (hadNext) {
                from++;
            }
            System.arraycopy(replay, replayIndex, values, from, amount);
            index = hadNext ? index + amount : index + amount - 1;
            current = values[index];
            values[index--] = null;
        } else {
            throw new IllegalStateException("Parser tried to reset to the marked place, but no mark was found");
        }
    }

}
