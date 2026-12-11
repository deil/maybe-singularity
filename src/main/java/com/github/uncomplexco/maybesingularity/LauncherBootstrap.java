package com.github.uncomplexco.maybesingularity;

import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;

/** Only JDK code may run on the installed classpath once the worker can rebuild it. */
final class LauncherBootstrap {
    static int start(Path root, Path libs) throws Throwable {
        var session = Files.createTempDirectory("maybe-singularity-");
        try {
            var snapshot = Files.createDirectories(session.resolve("initial/lib"));
            var urls = new ArrayList<URL>();
            try (var jars = Files.newDirectoryStream(libs, "*.jar")) {
                for (var jar : jars) {
                    var copy = Files.copy(jar, snapshot.resolve(jar.getFileName()));
                    urls.add(copy.toUri().toURL());
                }
            }
            // A system-loader parent would load the installed classes before the copies.
            try (var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
                var thread = Thread.currentThread();
                var previous = thread.getContextClassLoader();
                thread.setContextClassLoader(loader);
                try {
                    var launcher = loader.loadClass("com.github.uncomplexco.maybesingularity.LauncherKt");
                    return (int) launcher.getMethod("supervise", Path.class, Path.class).invoke(null, root, session);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                } finally {
                    thread.setContextClassLoader(previous);
                }
            }
        } finally {
            try (var paths = Files.walk(session)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
