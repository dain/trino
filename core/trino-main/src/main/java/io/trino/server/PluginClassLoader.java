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
package io.trino.server;

import com.google.common.collect.ImmutableList;
import io.airlift.classfile.ClassDefinition;
import io.airlift.classfile.HiddenClassDefiner;
import io.airlift.classfile.StandardClassDefiner;

import java.io.IOException;
import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.airlift.classfile.BytecodeExpressions.invokeStatic;
import static java.lang.StackWalker.Option.RETAIN_CLASS_REFERENCE;
import static java.lang.System.identityHashCode;
import static java.lang.reflect.AccessFlag.FINAL;
import static java.lang.reflect.AccessFlag.PRIVATE;
import static java.lang.reflect.AccessFlag.STATIC;
import static java.util.Objects.requireNonNull;

public class PluginClassLoader
        extends URLClassLoader
{
    private static final String GENERATED_PACKAGE = "io.trino.$gen";
    private static final StackWalker CALLER_CLASS_WALKER = StackWalker.getInstance(RETAIN_CLASS_REFERENCE);

    private final String pluginName;
    private final ClassLoader spiClassLoader;
    private final List<String> spiPackages;
    private final List<String> spiPackagesExcluded;
    private final List<String> spiResources;
    private final List<String> spiResourcesExcluded;
    private final Object generatedClassContextLock = new Object();

    private HiddenClassDefiner generatedClassDefiner;
    private Class<?> generatedClassAnchor;

    public PluginClassLoader(
            String pluginName,
            List<URL> urls,
            ClassLoader spiClassLoader,
            List<String> spiPackages,
            List<String> spiPackagesExcluded)
    {
        this(pluginName,
                urls,
                spiClassLoader,
                spiPackages,
                spiPackagesExcluded,
                spiPackages.stream()
                        .map(PluginClassLoader::classNameToResource)
                        .collect(toImmutableList()),
                spiPackagesExcluded.stream()
                        .map(PluginClassLoader::classNameToResource)
                        .collect(toImmutableList()));
    }

    private PluginClassLoader(
            String pluginName,
            List<URL> urls,
            ClassLoader spiClassLoader,
            Iterable<String> spiPackages,
            Iterable<String> spiPackagesExcluded,
            Iterable<String> spiResources,
            Iterable<String> spiResourcesExcluded)
    {
        // plugins should not have access to the system (application) class loader
        super(urls.toArray(new URL[0]), getPlatformClassLoader());
        this.pluginName = requireNonNull(pluginName, "pluginName is null");
        this.spiClassLoader = requireNonNull(spiClassLoader, "spiClassLoader is null");
        this.spiPackages = ImmutableList.copyOf(spiPackages);
        this.spiPackagesExcluded = ImmutableList.copyOf(spiPackagesExcluded);
        this.spiResources = ImmutableList.copyOf(spiResources);
        this.spiResourcesExcluded = ImmutableList.copyOf(spiResourcesExcluded);
    }

    public PluginClassLoader withUrl(URL url)
    {
        List<URL> urls = ImmutableList.<URL>builder().add(getURLs()).add(url).build();
        return new PluginClassLoader(pluginName, urls, spiClassLoader, spiPackages, spiPackagesExcluded, spiResources, spiResourcesExcluded);
    }

    public String getId()
    {
        return pluginName;
    }

    /**
     * Returns the hidden-class definition capability owned by this plugin loader. The lookup is a
     * caller capability: the original lookup must belong to the class making this request. An
     * original lookup created by plugin code, a lookup teleported into an engine class with
     * {@link MethodHandles#privateLookupIn}, or a replayed lookup belonging to another engine class
     * is rejected.
     */
    public final HiddenClassDefiner getGeneratedClassDefiner(MethodHandles.Lookup engineLookup)
    {
        requireNonNull(engineLookup, "engineLookup is null");
        if (!engineLookup.hasFullPrivilegeAccess() ||
                (engineLookup.lookupModes() & MethodHandles.Lookup.ORIGINAL) == 0 ||
                engineLookup.lookupClass().getClassLoader() != PluginClassLoader.class.getClassLoader() ||
                engineLookup.lookupClass() != CALLER_CLASS_WALKER.getCallerClass()) {
            throw new SecurityException("Generated class definition requires an original full-privilege engine lookup");
        }

        synchronized (generatedClassContextLock) {
            if (generatedClassDefiner == null) {
                initializeGeneratedClassDefiner();
            }
            return generatedClassDefiner;
        }
    }

    private void initializeGeneratedClassDefiner()
    {
        String anchorName = GENERATED_PACKAGE + "." + UUID.randomUUID().toString().replace("-", "");
        ClassDefinition anchorDefinition = ClassDefinition.define(ClassDesc.of(anchorName)).access(FINAL);
        anchorDefinition.method("lookup", MethodHandles.Lookup.class)
                .access(PRIVATE, STATIC)
                .body()
                .ret(invokeStatic(MethodHandles.class, "lookup", MethodHandles.Lookup.class));

        StandardClassDefiner anchorDefiner = StandardClassDefiner.builder(PluginClassLoader.class.getClassLoader())
                .overrideLoader(this)
                .build();
        Class<?> anchorClass = anchorDefiner.defineClass(anchorDefinition.build());
        try {
            Method lookupMethod = anchorClass.getDeclaredMethod("lookup");
            if (!lookupMethod.trySetAccessible()) {
                throw new IllegalStateException("Could not access generated class lookup anchor");
            }
            MethodHandles.Lookup lookup = (MethodHandles.Lookup) lookupMethod.invoke(null);
            generatedClassDefiner = HiddenClassDefiner.builder(lookup).build();
            generatedClassAnchor = anchorClass;
        }
        catch (ReflectiveOperationException e) {
            throw new RuntimeException("Could not initialize generated class lookup anchor", e);
        }
    }

    @Override
    public String toString()
    {
        return toStringHelper(this)
                .omitNullValues()
                .add("plugin", pluginName)
                .add("identityHash", "@" + Integer.toHexString(identityHashCode(this)))
                .toString();
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve)
            throws ClassNotFoundException
    {
        // grab the magic lock
        synchronized (getClassLoadingLock(name)) {
            // Check if class is in the loaded classes cache
            Class<?> cachedClass = findLoadedClass(name);
            if (cachedClass != null) {
                return resolveClass(cachedClass, resolve);
            }

            // If this is an SPI class, only check SPI class loader
            if (isSpiClass(name)) {
                try {
                    return resolveClass(spiClassLoader.loadClass(name), resolve);
                }
                catch (ClassNotFoundException e) {
                    if (hasClassLocally(name, resolve)) {
                        throw new ClassNotFoundException("SPI class '%s' was not found in the SPI classloader, but was found in the '%s' plugin classloader. Dependency providing this class should be added to the trino-spi provided scope.".formatted(name, pluginName), e);
                    }
                    throw new ClassNotFoundException("SPI class '%s' was not found in the SPI classloader. This is probably a bug in the dependencies.".formatted(name), e);
                }
            }

            // Look for class locally
            return super.loadClass(name, resolve);
        }
    }

    private Class<?> resolveClass(Class<?> clazz, boolean resolve)
    {
        if (resolve) {
            resolveClass(clazz);
        }
        return clazz;
    }

    private boolean hasClassLocally(String name, boolean resolve)
    {
        try {
            super.loadClass(name, resolve);
            return true;
        }
        catch (Exception e) {
            return false;
        }
    }

    @Override
    public URL getResource(String name)
    {
        // If this is an SPI resource, only check SPI class loader
        if (isSpiResource(name)) {
            return spiClassLoader.getResource(name);
        }

        // Look for resource locally
        return super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name)
            throws IOException
    {
        // If this is an SPI resource, use SPI resources
        if (isSpiClass(name)) {
            return spiClassLoader.getResources(name);
        }

        // Use local resources
        return super.getResources(name);
    }

    private boolean isSpiClass(String name)
    {
        return spiPackages.stream().anyMatch(name::startsWith) && spiPackagesExcluded.stream().noneMatch(name::startsWith);
    }

    private boolean isSpiResource(String name)
    {
        return spiResources.stream().anyMatch(name::startsWith) && spiResourcesExcluded.stream().noneMatch(name::startsWith);
    }

    private static String classNameToResource(String className)
    {
        return className.replace('.', '/');
    }
}
