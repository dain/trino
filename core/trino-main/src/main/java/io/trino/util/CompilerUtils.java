/*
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
package io.trino.util;

import com.google.common.base.CharMatcher;

import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static java.time.ZoneOffset.UTC;

public final class CompilerUtils
{
    private static final AtomicLong CLASS_ID = new AtomicLong();
    private static final DateTimeFormatter TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final String PACKAGE_PREFIX = "io.trino.$gen.";
    private static final Optional<Path> DUMP_CLASSES_DIRECTORY = Optional.ofNullable(System.getProperty("trino.compiler.dump-classes-directory")).map(Path::of);
    // Maximum symbol table entry allowed by the JVM class file format
    private static final int MAX_SYMBOL_TABLE_ENTRY_LENGTH = 65535;
    // Leave enough of a buffer between the maximum generated class name length and the symbol table limit
    // so that method handles and other symbols that embed the class name can be encoded without failing
    private static final int MAX_CLASS_NAME_LENGTH = MAX_SYMBOL_TABLE_ENTRY_LENGTH - 8192;

    private CompilerUtils() {}

    public static String makeClassName(String baseName, Optional<String> suffix)
    {
        String classNameSuffix = "";
        if (DUMP_CLASSES_DIRECTORY.isPresent()) {
            classNameSuffix = "_" + suffix.orElseGet(() -> Instant.now().atZone(UTC).format(TIMESTAMP_FORMAT)) + "_" + CLASS_ID.incrementAndGet();
        }

        int addedNameLength = PACKAGE_PREFIX.length() + classNameSuffix.length();

        // truncate the baseName to ensure that we don't exceed the bytecode limit on class names, while also ensuring
        // the class suffix and unique ID are fully preserved to avoid conflicts with other generated class names
        if (baseName.length() + addedNameLength > MAX_CLASS_NAME_LENGTH) {
            baseName = baseName.substring(0, MAX_CLASS_NAME_LENGTH - addedNameLength);
        }

        return PACKAGE_PREFIX + toJavaIdentifierString(baseName + classNameSuffix);
    }

    public static String makeClassName(String baseName)
    {
        return makeClassName(baseName, Optional.empty());
    }

    public static String toJavaIdentifierString(String value)
    {
        return CharMatcher.forPredicate(Character::isJavaIdentifierPart).negate().replaceFrom(value, '_');
    }

    public static boolean isClassDumpEnabled()
    {
        return DUMP_CLASSES_DIRECTORY.isPresent();
    }
}
