package dev.crystal.plugins.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pf4j.PluginWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.crystal.plugins.api.ConflictResolver;
import dev.crystal.plugins.api.PluginArtifact;
import dev.crystal.plugins.api.PluginSource;
import dev.crystal.plugins.runtime.internal.CrystalPluginManager;
import dev.crystal.plugins.runtime.internal.PluginCache;
import dev.crystal.plugins.runtime.internal.PluginInstaller;
import dev.crystal.plugins.runtime.internal.PluginScopes;
import dev.crystal.plugins.runtime.internal.RoleRegistry;
import dev.crystal.plugins.runtime.internal.Roles;

/**
 * The single boundary between a host application and its plugins.
 *
 * <pre>{@code
 * try (PluginService plugins = PluginService.builder()
 *         .source(myRemoteCatalog)                // where jars come from (the app's code, may use the network)
 *         .cacheDirectory(appDataDir.resolve("plugins"))
 *         .expose(EventBus.class, bus)            // host services plugins may @Inject
 *         .build()) {
 *     plugins.start();                            // loads from the local cache; no network if all cached
 *     Set<ReportExporter> exporters = plugins.roles(ReportExporter.class);  // live view
 *     ReportScreen screen = plugins.create(ReportScreen.class);            // @Inject Set<ReportExporter>
 *     ...
 *     plugins.install("sna-reader");              // add one plugin (and what it lacks) now, no restart
 *     UpdateReport report = plugins.checkForUpdates();   // install what the source offers, from the next start
 * }
 * }</pre>
 *
 * <p>Internally: jars live in a local, content-addressed cache; PF4J loads them from there (one classloader
 * per plugin, dependency ordering, unload) and Guice wires them (one injector per plugin, dropped with its
 * classloader). Neither library appears in this class's API.
 */
public final class PluginService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PluginService.class);

    /**
     * The plugin id under which the application's own role implementations take part (see {@link #start()}),
     * for {@code @Replaces} and a {@link ConflictResolver}. No plugin can have it.
     */
    public static final String APPLICATION = "application";
    /** Their version: below any plugin's, so among equals a plugin is preferred to what the application brings. */
    public static final String APPLICATION_VERSION = "0.0.0";

    private final PluginCache cache;
    private final boolean ownsCache;
    private final PluginInstaller installer;
    private final CrystalPluginManager manager;
    private final RoleRegistry registry;
    private final PluginScopes scopes;
    private List<PluginArtifact> active = List.of();
    private final ClassLoader applicationLoader;
    private boolean started;
    private boolean closed;
    private final List<Runnable> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<java.util.function.Function<Set<String>, Runnable>> holdListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<java.util.function.Consumer<String>> unloadListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private PluginService(Builder builder) {
        this.registry = new RoleRegistry(builder.conflictResolver);
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        this.applicationLoader = !builder.applicationImplementations ? null
                : context != null ? context : PluginService.class.getClassLoader();
        this.ownsCache = builder.cacheDirectory == null;
        try {
            this.cache = new PluginCache(ownsCache
                    ? Files.createTempDirectory("crystal-plugins")
                    : builder.cacheDirectory);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create a temporary plugin cache", e);
        }
        this.installer = new PluginInstaller(cache, builder.source, builder.defaults);

        this.manager = new CrystalPluginManager(cache.root());
        this.scopes = new PluginScopes(Map.copyOf(builder.exposed), registry, manager::getExtensionClassNames);
        manager.bind(scopes);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Loads and starts every installed plugin, from the local cache.
     *
     * <p>Starting never installs anything: the {@link PluginSource} is a catalog, and what is installed changes
     * only through {@link #install}, {@link #uninstall}, {@link #checkForUpdates()} and {@link #installAll()}. So a
     * new cache starts with no plugins, and a start never uses the network; the one exception is restoring an
     * installed jar missing from the cache (the same version, never an upgrade).
     *
     * <p>A plugin that fails (unresolvable dependency, exception in {@code onStart}) is reported by
     * {@link #plugins()}; it does not prevent the others from starting.
     *
     * <p>The application's own implementations start first: for every role in a {@code META-INF/crystal/roles.idx}
     * of the application's class path, the classes its {@code META-INF/services} declare for that role (what
     * {@code ServiceLoader} would find, built once, here, with {@code @Inject} of exposed services). From then on
     * they are one more contribution, under the id {@value #APPLICATION}: in {@link #roles}, {@link #preferred},
     * {@code create()}d objects and what plugins inject, through the {@link ConflictResolver} like the rest (a
     * plugin's {@code @Replaces("application")} hides them). The class path is the thread context class loader's
     * when the service is built. {@code builder().applicationImplementations(false)} leaves them out.
     */
    public synchronized void start() {
        checkOpen();
        if (started) {
            return;
        }
        List<PluginArtifact> installed = installer.prepare();
        started = true;
        active = installed;
        if (applicationLoader != null) {
            try {
                scopes.activateApplication(applicationLoader, APPLICATION, APPLICATION_VERSION);
            } catch (RuntimeException e) {
                log.error("The application's own role implementations failed to start", e);
            }
        }
        manager.usePlugins(installed.stream().map(cache::path).toList());
        manager.loadPlugins();
        manager.startPlugins();
        for (PluginWrapper plugin : manager.getPlugins()) {
            if (plugin.getFailedException() != null) {
                log.error("Plugin '{}' failed", plugin.getPluginId(), plugin.getFailedException());
            }
        }
        changed();
    }

    /**
     * Calls {@code listener} after every change to what is running or installed: {@link #start()},
     * {@link #install}, {@link #uninstall} and {@link #uninstallOnNextStart}, whoever triggers them. For menus and
     * windows built from the plugins (role views are live already; this is for what the application derives from
     * them). Runs on the thread that made the change; a Swing listener should hop to the event dispatch thread.
     * A listener that throws is logged and does not affect the others.
     *
     * @return closing it stops the notifications
     */
    public AutoCloseable onChange(Runnable listener) {
        listeners.add(Objects.requireNonNull(listener));
        return () -> listeners.remove(listener);
    }

    /**
     * Calls {@code listener} with the id of each plugin about to be unloaded, while its classes still load: before
     * it is stopped and its classloader closed, dependents first, by {@link #uninstall} and {@link #close()}. For
     * letting go of what the application took from the plugin and would keep using (a look and feel, a renderer, a
     * cached instance): {@link #onChange} comes after, when the classloader is closed and it is too late.
     *
     * <p>Runs synchronously on the thread that unloads (a panel's Remove runs on the event dispatch thread, so a
     * Swing listener there may touch Swing directly; elsewhere it should use {@code invokeAndWait}). A listener
     * that throws is logged and does not stop the unload.
     *
     * @return closing it stops the notifications
     */
    public AutoCloseable beforeUnload(java.util.function.Consumer<String> listener) {
        unloadListeners.add(Objects.requireNonNull(listener));
        return () -> unloadListeners.remove(listener);
    }

    /** What {@link #remove} did: plugins removed now, and plugins that go on the next start. */
    public record Removal(List<String> now, List<String> nextStart) {
        public Removal {
            now = List.copyOf(now);
            nextStart = List.copyOf(nextStart);
        }
    }

    /**
     * Lets the application give up what it holds of plugins about to be removed, so {@link #remove} can remove
     * them now instead of on the next start. {@code release} is called synchronously, on the thread calling
     * {@code remove}, with the plugins going (the one asked for and its dependents) when something still holds
     * them. It lets go of its references (closes windows built with {@link #building}, drops cached instances) and
     * returns what to do once the removal is done (reopen what it closed, now without them), or null. That runs on
     * the same thread, after the removal, whether it happened now or was deferred.
     *
     * @return closing it stops the notifications
     */
    public AutoCloseable whenHeld(java.util.function.Function<Set<String>, Runnable> release) {
        holdListeners.add(Objects.requireNonNull(release));
        return () -> holdListeners.remove(release);
    }

    /**
     * Removes {@code pluginId} and what depends on it: now if nothing holds them, otherwise after asking the
     * application to let go ({@link #whenHeld}), and if something still holds them, on the next start. The one
     * call a plugin window needs.
     *
     * @throws IllegalArgumentException if {@code pluginId} is not loaded
     */
    public synchronized Removal remove(String pluginId) {
        return remove(List.of(pluginId));
    }

    /** {@link #remove(String)} of several at once: the application lets go once, and hears of one change. */
    public synchronized Removal remove(java.util.Collection<String> pluginIds) {
        checkOpen();
        Set<String> going = going(pluginIds);
        List<Runnable> afterwards = new ArrayList<>();
        if (!registry.holdersOutside(going).isEmpty() && !holdListeners.isEmpty()) {
            for (java.util.function.Function<Set<String>, Runnable> release : holdListeners) {
                try {
                    Runnable after = release.apply(new java.util.TreeSet<>(going));
                    if (after != null) {
                        afterwards.add(after);
                    }
                } catch (RuntimeException e) {
                    log.error("Plugin hold listener failed for {}", going, e);
                }
            }
            // Application holders are weak references: what the application let go is gone after a collection.
            for (int i = 0; i < 5 && !registry.holdersOutside(going).isEmpty(); i++) {
                System.gc();
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        List<String> free = registry.holdersOutside(going).isEmpty() ? List.copyOf(pluginIds)
                : pluginIds.stream().filter(id -> heldBy(id).isEmpty()).toList();
        List<String> now = free.isEmpty() ? List.of() : uninstall(free).stream().map(PluginInfo::id).toList();
        Set<String> held = new java.util.LinkedHashSet<>();
        pluginIds.stream().filter(id -> !now.contains(id)).forEach(id -> held.addAll(uninstallOnNextStart(id)));
        for (Runnable after : afterwards) {
            try {
                after.run();
            } catch (RuntimeException e) {
                log.error("Plugin hold listener's follow-up failed", e);
            }
        }
        held.retainAll(pendingRemovals());
        return new Removal(now, List.copyOf(held));
    }

    private void unloading(List<String> leavesFirst) {
        for (String id : leavesFirst) {
            for (java.util.function.Consumer<String> listener : unloadListeners) {
                try {
                    listener.accept(id);
                } catch (RuntimeException e) {
                    log.error("Plugin unload listener failed for '{}'", id, e);
                }
            }
        }
    }

    private void changed() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.error("Plugin change listener failed", e);
            }
        }
    }

    /**
     * Updates what is installed to what the {@link PluginSource} offers now: an installed plugin offered in
     * another version is updated (with any dependency the new version newly needs). Nothing else is installed
     * or removed; the report lists what else is {@code available} (install it with {@link #install}) and what is
     * installed but no longer offered.
     *
     * <p>Each jar is downloaded once and verified by SHA-256. All-or-nothing: if anything fails, the installed set
     * is left as it was. The updates take effect the next time a {@code PluginService} starts on this cache;
     * plugins already running are not touched.
     *
     * @throws IllegalStateException if no source is configured
     * @throws PluginException       if the source cannot be read or serves something other than it advertised
     */
    public synchronized UpdateReport checkForUpdates() {
        checkOpen();
        return installer.updateInstalled(inUse());
    }

    /**
     * Makes the installed set exactly what the {@link PluginSource} offers: adds, updates and removes. For
     * drop-in folders and managed deployments, where the source <em>is</em> the list of plugins to have; called
     * before {@link #start()}, the start loads them. Same guarantees and timing as {@link #checkForUpdates()}.
     */
    public synchronized UpdateReport installAll() {
        checkOpen();
        return installer.installAll(inUse());
    }

    /**
     * What the {@link PluginSource} offers that is not installed, sorted by id: the "can be installed" list of a
     * plugin window. Consults the source (it may use the network) and changes nothing; {@link #install} adds one.
     *
     * @throws IllegalStateException if no source is configured
     * @throws PluginException       if the source cannot be read
     */
    public List<PluginArtifact> available() {
        checkOpen();
        return installer.available();
    }

    /**
     * What {@code artifact} (from {@link #available()}) brings, as its catalog tells it: roles it implements and
     * defines, plugins it requires. Empty when the catalog cannot tell without downloading it. Local catalogs
     * (a directory, the bundled plugins) read it from the jar's metadata; nothing is downloaded.
     */
    public java.util.Optional<dev.crystal.plugins.api.PluginDescription> describe(PluginArtifact artifact) {
        return installer.describe(artifact);
    }

    /**
     * The loaded plugins with an extension that answers {@code key} for {@code role} (see {@code @Answers}), read
     * from their metadata, ignoring case.
     *
     * @param role the role interface's class name (a plugin-defined role need not be loadable here)
     */
    public List<String> answering(String role, String key) {
        List<String> ids = new ArrayList<>();
        for (PluginWrapper plugin : manager.getPlugins()) {
            try (java.io.InputStream in = Files.newInputStream(plugin.getPluginPath())) {
                if (PluginSources.describeJar(in).map(d -> d.answers(role, key)).orElse(false)) {
                    ids.add(plugin.getPluginId());
                }
            } catch (IOException e) {
                log.debug("Cannot read {}", plugin.getPluginPath(), e);
            }
        }
        ids.sort(null);
        return ids;
    }

    /**
     * What the catalog offers, not installed, that answers {@code key} for {@code role}: whom to install when
     * nothing installed handles something. Uses {@link #describe}, so it needs a catalog that describes its
     * plugins (local ones do; a remote one publishes each plugin's metadata). May use the network.
     */
    public List<PluginArtifact> availableAnswering(String role, String key) {
        return describeAll(available()).entrySet().stream()
                .filter(e -> e.getValue().map(d -> d.answers(role, key)).orElse(false))
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * The descriptions of {@code artifacts}, all asked for at once: describing a catalog one plugin at a time waits
     * for each answer in turn, and a remote catalog answers each over the network. In the order given.
     */
    public Map<PluginArtifact, java.util.Optional<dev.crystal.plugins.api.PluginDescription>> describeAll(
            List<PluginArtifact> artifacts) {
        Map<PluginArtifact, java.util.concurrent.Future<java.util.Optional<dev.crystal.plugins.api.PluginDescription>>> asked =
                new LinkedHashMap<>();
        try (java.util.concurrent.ExecutorService each = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (PluginArtifact artifact : artifacts) {
                asked.put(artifact, each.submit(() -> describe(artifact)));
            }
        }
        Map<PluginArtifact, java.util.Optional<dev.crystal.plugins.api.PluginDescription>> described = new LinkedHashMap<>();
        asked.forEach((artifact, answer) -> {
            try {
                described.put(artifact, answer.get());
            } catch (java.util.concurrent.ExecutionException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                described.put(artifact, java.util.Optional.empty());
            }
        });
        return described;
    }

    /** The actions offered by the loaded plugins' extensions (see {@code @Offers}), read from their metadata. */
    public List<dev.crystal.plugins.api.Offer> offering() {
        List<dev.crystal.plugins.api.Offer> offers = new ArrayList<>();
        for (PluginWrapper plugin : manager.getPlugins()) {
            try (java.io.InputStream in = Files.newInputStream(plugin.getPluginPath())) {
                PluginSources.describeJar(in).ifPresent(d -> offers.addAll(d.offers()));
            } catch (IOException e) {
                log.debug("Cannot read {}", plugin.getPluginPath(), e);
            }
        }
        return offers;
    }

    /**
     * What the catalog offers, not installed, grouped by the artifact that brings it: whom to install for an
     * offer. Uses {@link #describe}, so it needs a catalog that describes its plugins (local ones do; a remote
     * one publishes each plugin's metadata). May use the network.
     */
    public Map<PluginArtifact, List<dev.crystal.plugins.api.Offer>> availableOffering() {
        Map<PluginArtifact, List<dev.crystal.plugins.api.Offer>> result = new LinkedHashMap<>();
        describeAll(available()).forEach((artifact, description) -> {
            List<dev.crystal.plugins.api.Offer> offers = description
                    .map(dev.crystal.plugins.api.PluginDescription::offers).orElse(List.of());
            if (!offers.isEmpty()) {
                result.put(artifact, offers);
            }
        });
        return result;
    }

    /** Whether {@code artifact} is one the application carries inside itself (its default plugins). */
    public boolean isBundled(PluginArtifact artifact) {
        return installer.isBundled(artifact);
    }

    /** Whether the installed plugin {@code pluginId} is the very jar the application carries inside itself. */
    public boolean isBundled(String pluginId) {
        return installer.installed(pluginId).map(installer::isBundled).orElse(false);
    }

    /**
     * Where an artifact from {@link #available()} comes from, as its source words it ("plugins folder", "GitHub
     * release"...); see {@link PluginSource#origin}.
     */
    public String origin(PluginArtifact artifact) {
        return installer.origin(artifact);
    }

    private Set<String> inUse() {
        return active.stream().map(PluginArtifact::sha256).collect(Collectors.toSet());
    }

    /**
     * Installs {@code pluginId} from the {@link PluginSource}, together with the dependencies it lacks, and
     * starts them now: when this method returns, their role implementations are in every {@link #roles} view.
     * The plugins already running are not touched, but for one with something {@code @OnlyWith} them: it is loaded
     * again to offer it, or offers it from the next start if something holds it.
     *
     * <p>Dependencies come from the jars' own {@code Plugin-Dependencies}; each jar is downloaded once and
     * verified by SHA-256. A plugin already installed keeps its version, and a running plugin is never
     * replaced (that needs unloading). If anything does not fit, nothing is installed. The new plugins are
     * recorded in the installed set before they are loaded, so they are there on the next start too.
     *
     * @return the plugins this call added, dependencies first, with their status now (a plugin whose
     *         {@code onStart} throws is {@code FAILED}); empty if {@code pluginId} was already loaded
     * @throws IllegalStateException if the service is not started, or has no source
     * @throws PluginException       if the plugin or a dependency is not offered, a version does not fit, or a
     *                               download fails; nothing has changed then
     */
    public synchronized List<PluginInfo> install(String pluginId) {
        checkOpen();
        if (!started) {
            throw new IllegalStateException("install() adds plugins to a running service; call start() first "
                    + "(before starting, checkForUpdates() installs what the source offers)");
        }
        if (manager.getPlugin(pluginId) != null) {
            // Already running; if its removal was pending, this cancels it.
            active.stream().filter(a -> a.id().equals(pluginId)).findFirst()
                    .filter(a -> !installer.installedIds().contains(pluginId))
                    .ifPresent(a -> {
                        installer.add(List.of(a));
                        changed();
                    });
            return List.of();
        }
        Map<String, String> loaded = new LinkedHashMap<>();
        manager.getPlugins().forEach(p -> loaded.put(p.getPluginId(), p.getDescriptor().getVersion()));
        List<PluginArtifact> plan = installer.plan(pluginId, loaded, manager.getVersionManager());

        installer.add(plan);
        List<PluginArtifact> nowActive = new ArrayList<>(active);
        nowActive.addAll(plan);
        active = List.copyOf(nowActive);

        for (PluginArtifact artifact : plan) {
            manager.loadPlugin(cache.path(artifact));
        }
        for (PluginArtifact artifact : plan) {
            if (manager.getPlugin(artifact.id()) != null) {
                manager.startPlugin(artifact.id());
            }
        }
        List<String> offerMore = manager.optionalDependents(plan.stream().map(PluginArtifact::id).toList());
        if (registry.holdersOutside(Set.copyOf(offerMore)).isEmpty()) {
            unload(offerMore);
            loadAgain(offerMore);
        } else {
            log.info("{} offer what is only with '{}' from the next start: something holds them", offerMore, pluginId);
        }
        changed();
        List<PluginInfo> all = plugins();
        return plan.stream()
                .map(a -> all.stream().filter(i -> i.id().equals(a.id())).findFirst().orElseThrow())
                .toList();
    }

    /**
     * Removes {@code pluginId} and every plugin that depends on it: stops and unloads them, sub-plugins first,
     * dropping each one's classloader and injector together, and takes them out of the installed set. Their
     * implementations leave every {@link #roles} view at once; implementations they replaced come back.
     *
     * <p>Only a clean plugin is unloaded: if something outside the plugins being removed holds a fixed reference
     * to one of their implementations (a single {@code @Inject Role} in another plugin, or in a live object of the
     * application, e.g. an injector a Guice-module role was installed in), nothing is done. {@link #heldBy} tells
     * beforehand; {@link #uninstallOnNextStart} removes them when nothing can hold them any more.
     * {@code Set<Role>} views and {@code Provider<Role>} never pin a plugin.
     *
     * <p>A plugin with something {@code @OnlyWith} one of them is not removed: it is unloaded before them, while what
     * it reaches of them is still there, and loaded again after, without it.
     *
     * @return the removed plugins, sub-plugins first, as {@code UNLOADED}
     * @throws IllegalArgumentException  if {@code pluginId} is not loaded
     * @throws PluginRetainedException  if a removed plugin is still held from outside
     */
    public synchronized List<PluginInfo> uninstall(String pluginId) {
        return uninstall(List.of(pluginId));
    }

    private List<PluginInfo> uninstall(java.util.Collection<String> pluginIds) {
        checkOpen();
        List<String> leavesFirst = withDependents(pluginIds);
        List<String> holders = registry.holdersOutside(going(pluginIds));
        if (!holders.isEmpty()) {
            throw new PluginRetainedException(leavesFirst, holders);
        }
        List<PluginInfo> removed = leavesFirst.stream()
                .map(id -> new PluginInfo(id, manager.getPlugin(id).getDescriptor().getVersion(),
                        PluginInfo.Status.UNLOADED, Optional.empty()))
                .toList();

        installer.remove(Set.copyOf(leavesFirst));
        active = active.stream().filter(a -> !leavesFirst.contains(a.id())).toList();
        List<String> offerLess = manager.optionalDependents(leavesFirst);
        unload(offerLess);
        unload(leavesFirst);
        loadAgain(offerLess);
        changed();
        return removed;
    }

    /**
     * Who would prevent {@link #uninstall}{@code (pluginId)} right now: {@code plugin 'id'} for another plugin, the
     * class name for an application object, holding a fixed reference to an implementation of {@code pluginId} or of
     * a plugin depending on it, or of one that is unloaded for a moment because it has something only with them.
     * Empty when it can be uninstalled now; no need to try and catch.
     *
     * @throws IllegalArgumentException if {@code pluginId} is not loaded
     */
    public List<String> heldBy(String pluginId) {
        return registry.holdersOutside(going(List.of(pluginId)));
    }

    /** What {@link #uninstall} unloads: the plugin, what depends on it, and what has something only with them. */
    private Set<String> going(java.util.Collection<String> pluginIds) {
        List<String> leavesFirst = withDependents(pluginIds);
        Set<String> going = new java.util.HashSet<>(leavesFirst);
        going.addAll(manager.optionalDependents(leavesFirst));
        return going;
    }

    private void unload(List<String> leavesFirst) {
        unloading(leavesFirst);
        manager.unloadInOrder(leavesFirst);
    }

    /** Loads and starts again plugins that were unloaded, what they depend on first. */
    private void loadAgain(List<String> leavesFirst) {
        List<String> dependenciesFirst = new ArrayList<>(leavesFirst);
        java.util.Collections.reverse(dependenciesFirst);
        for (String id : dependenciesFirst) {
            active.stream().filter(a -> a.id().equals(id)).findFirst().ifPresent(a -> manager.loadPlugin(cache.path(a)));
        }
        for (String id : dependenciesFirst) {
            if (manager.getPlugin(id) != null) {
                manager.startPlugin(id);
            }
        }
    }

    /**
     * Takes {@code pluginId}, and the plugins depending on it, out of the installed set without unloading them:
     * they keep running until this service closes, and the next start does not load them. For plugins
     * {@link #heldBy} something that lives as long as the application. {@link #install} of the same plugin before
     * then cancels its removal.
     *
     * @return the plugins that will be gone on the next start, sub-plugins first
     */
    public synchronized List<String> uninstallOnNextStart(String pluginId) {
        checkOpen();
        List<String> leavesFirst = manager.getPlugin(pluginId) == null ? List.of(pluginId) : withDependents(pluginId);
        installer.remove(Set.copyOf(leavesFirst));
        changed();
        return leavesFirst;
    }

    /** Plugins still running but no longer installed ({@link #uninstallOnNextStart}): gone on the next start. */
    public Set<String> pendingRemovals() {
        Set<String> installed = installer.installedIds();
        return manager.getPlugins().stream().map(PluginWrapper::getPluginId)
                .filter(id -> !installed.contains(id)).collect(Collectors.toCollection(java.util.TreeSet::new));
    }

    private List<String> withDependents(java.util.Collection<String> pluginIds) {
        return pluginIds.stream().flatMap(id -> withDependents(id).stream()).distinct().toList();
    }

    private List<String> withDependents(String pluginId) {
        if (manager.getPlugin(pluginId) == null) {
            throw new IllegalArgumentException("Plugin '" + pluginId + "' is not loaded");
        }
        return manager.withDependents(pluginId);
    }

    /**
     * Every role defined on the class path (the context class loader's) or by a plugin that is running: the
     * interfaces their {@code META-INF/crystal/roles.idx} list.
     */
    public synchronized Set<Class<?>> definedRoles() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        Set<Class<?>> roles = Roles.indexed(context != null ? context : PluginService.class.getClassLoader());
        manager.getStartedPlugins().forEach(plugin -> roles.addAll(Roles.indexed(plugin.getPluginClassLoader())));
        return roles;
    }

    /**
     * Live, read-only view of the active implementations of {@code role} that the {@link ConflictResolver}
     * lets through, most preferred first (by default: minus the ones replaced with {@code @Replaces}, highest
     * version first). The same set keeps reflecting plugins as they start and stop, and replacements as they
     * come and go; iterate it, do not copy it.
     *
     * @throws IllegalArgumentException if {@code role} is not a {@code @RoleInterface}
     */
    public <T> Set<T> roles(Class<T> role) {
        requireRole(role);
        return registry.view(role);
    }

    /**
     * Creates an application object, injecting its {@code jakarta.inject.Inject} dependencies: exposed host
     * services, {@code Set<SomeRole>} (live), a single {@code SomeRole} (the preferred implementation when the
     * object is created) and {@code Provider<SomeRole>} (the preferred one on every {@code get()}). The
     * application never touches the injector.
     */
    public <T> T create(Class<T> type) {
        checkOpen();
        return scopes.create(type);
    }

    /**
     * The preferred implementation of {@code role} right now: what a single {@code @Inject Role} receives (by
     * default, the one of highest version, after {@code @Replaces}). Meant for dependency-injection adapters;
     * application code injects instead. Whoever keeps the result holds a fixed reference: see
     * {@link #building} and {@link #uninstall}.
     *
     * @throws IllegalArgumentException if {@code role} is not a {@code @RoleInterface}
     * @throws java.util.NoSuchElementException if no active plugin provides it
     */
    public <T> T preferred(Class<T> role) {
        requireRole(role);
        return scopes.preferred(role);
    }

    /**
     * The visible implementations of {@code role} now, as a fixed list rather than a live view: for what has to
     * be consumed before any injection exists, typically roles that configure the application's own container
     * while it is being built. Called inside {@link #building}, the implementations are recorded as held by what
     * is built, so {@link #uninstall} refuses to pull them from under it:
     *
     * <pre>{@code
     * Injector injector = plugins.building(() ->
     *         Guice.createInjector(new AppModule(plugins.snapshot(Extension.class)), PluginsModule.of(plugins)));
     * }</pre>
     */
    public <T> List<T> snapshot(Class<T> role) {
        requireRole(role);
        return scopes.snapshot(role);
    }

    /**
     * Runs {@code build}, typically a dependency-injection container constructing one object, and records every
     * implementation {@link #preferred} or {@link #snapshot} hands out meanwhile as held by the object
     * {@code build} returns, until that object is garbage collected. This is how {@link #uninstall} knows that an
     * application object still holds a plugin; {@link #create} and the adapters work this way. Calls nest: an
     * object built inside another is the holder of what it received itself.
     */
    public <T> T building(Supplier<T> build) {
        checkOpen();
        return scopes.building(build);
    }

    /**
     * Every installed plugin, in load order, followed by those rejected while resolving (missing dependency,
     * or a dependency version other than the one they were compiled against), as {@code FAILED} with the
     * reason.
     */
    public List<PluginInfo> plugins() {
        List<PluginInfo> result = new ArrayList<>();
        for (PluginWrapper plugin : manager.getPlugins()) {
            result.add(describe(plugin));
        }
        for (CrystalPluginManager.Rejection rejection : manager.rejections()) {
            result.add(new PluginInfo(rejection.pluginId(), rejection.version(), PluginInfo.Status.FAILED,
                    Optional.of(rejection.failure())));
        }
        return result;
    }

    /**
     * Every role that has an active implementation, sorted by name: who defines it (a plugin, or the application)
     * and its implementations, each with the plugin it comes from and whether it is visible or hidden by the
     * {@link ConflictResolver}. Together with {@link #plugins()}, the model of a plugin panel.
     */
    public List<RoleInfo> roleTree() {
        Map<Class<?>, List<RoleInfo.Implementation>> byRole = new LinkedHashMap<>();
        for (RoleRegistry.Entry e : registry.entries()) {
            byRole.computeIfAbsent(e.role(), r -> new ArrayList<>()).add(
                    new RoleInfo.Implementation(e.pluginId(), e.instance().getClass().getName(), e.visible()));
        }
        List<RoleInfo> tree = new ArrayList<>();
        byRole.forEach((role, implementations) -> tree.add(new RoleInfo(role.getName(), definer(role),
                implementations)));
        tree.sort(Comparator.comparing(RoleInfo::role));
        return tree;
    }

    private Optional<String> definer(Class<?> role) {
        return manager.getPlugins().stream().filter(p -> p.getPluginClassLoader() == role.getClassLoader())
                .map(PluginWrapper::getPluginId).findFirst();
    }

    private PluginInfo describe(PluginWrapper plugin) {
        List<PluginInfo.ExtensionInfo> extensions = new ArrayList<>();
        for (String className : new java.util.TreeSet<>(manager.getExtensionClassNames(plugin.getPluginId()))) {
            try {
                Class<?> type = Class.forName(className, false, plugin.getPluginClassLoader());
                List<String> roles = Roles.of(type).stream().map(Class::getName).toList();
                dev.crystal.plugins.api.Replaces replaces = type.getAnnotation(dev.crystal.plugins.api.Replaces.class);
                if (!roles.isEmpty()) {
                    extensions.add(new PluginInfo.ExtensionInfo(className, roles,
                            replaces == null ? List.of() : List.of(replaces.value())));
                }
            } catch (ClassNotFoundException | LinkageError e) {
                log.debug("Cannot describe extension {} of {}", className, plugin.getPluginId(), e);
            }
        }
        List<String> dependencies = plugin.getDescriptor().getDependencies().stream()
                .map(d -> d.getPluginVersionSupport() == null || "*".equals(d.getPluginVersionSupport())
                        ? d.getPluginId() + (d.isOptional() ? "?" : "")
                        : d.getPluginId() + "@" + d.getPluginVersionSupport())
                .toList();
        List<String> defines = new ArrayList<>();
        Optional<String> apiVersion = Optional.empty();
        Optional<String> name = Optional.empty();
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(plugin.getPluginPath().toFile())) {
            java.util.jar.Manifest manifest = jar.getManifest();
            if (manifest != null) {
                apiVersion = Optional.ofNullable(manifest.getMainAttributes().getValue("Crystal-Api-Version"));
                name = Optional.ofNullable(manifest.getMainAttributes().getValue("Plugin-Name"));
            }
            java.util.zip.ZipEntry index = jar.getEntry("META-INF/crystal/roles.idx");
            if (index != null) {
                try (java.io.InputStream in = jar.getInputStream(index)) {
                    for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                            .split("\\R")) {
                        String entry = line.replaceFirst("#.*", "").strip();
                        if (!entry.isEmpty()) {
                            defines.add(entry);
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.debug("Cannot read {}", plugin.getPluginPath(), e);
        }
        return new PluginInfo(plugin.getPluginId(), plugin.getDescriptor().getVersion(), status(plugin),
                Optional.ofNullable(plugin.getFailedException()), extensions, defines, dependencies, apiVersion, name);
    }

    /** Stops every plugin (dependents first) and releases their classloaders and injectors. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        List<String> all = new ArrayList<>(manager.getResolvedPlugins().stream().map(PluginWrapper::getPluginId)
                .toList());
        java.util.Collections.reverse(all); // dependents first
        unloading(all);
        manager.stopPlugins();
        manager.unloadPlugins();
        scopes.deactivateApplication(APPLICATION);
        if (ownsCache) {
            deleteRecursively(cache.root());
        }
    }

    private static PluginInfo.Status status(PluginWrapper plugin) {
        return switch (plugin.getPluginState()) {
            case STARTED -> PluginInfo.Status.STARTED;
            case STOPPED -> PluginInfo.Status.STOPPED;
            case FAILED -> PluginInfo.Status.FAILED;
            case DISABLED -> PluginInfo.Status.DISABLED;
            default -> PluginInfo.Status.RESOLVED;
        };
    }

    private static void requireRole(Class<?> role) {
        if (!Roles.isRole(role)) {
            throw new IllegalArgumentException(role.getName() + " is not an interface annotated with @RoleInterface");
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("PluginService is closed");
        }
    }

    private static void deleteRecursively(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.debug("Cannot delete {}", p, e);
                }
            });
        } catch (IOException e) {
            log.debug("Cannot clean {}", root, e);
        }
    }

    /** Configures a {@link PluginService}. Everything is optional. */
    public static final class Builder {
        private PluginSource source;
        private PluginSource defaults;
        private Path cacheDirectory;
        private ConflictResolver conflictResolver = ConflictResolver.standard();
        private final Map<Class<?>, Object> exposed = new LinkedHashMap<>();
        private boolean applicationImplementations = true;

        private Builder() {
        }

        /**
         * Where plugin jars come from. Optional: without a source the service runs from whatever the cache
         * already holds.
         */
        public Builder source(PluginSource source) {
            this.source = Objects.requireNonNull(source);
            return this;
        }

        /**
         * Plugins shipped with the application (typically {@link PluginSources#bundled()}): installed on the first
         * start of the cache, extracted and verified into it, without any network. After that they are ordinary
         * installed plugins: an uninstalled one does not come back, {@link PluginService#install} can take any of
         * them again, and {@link PluginService#checkForUpdates()} considers them when the main source does not
         * offer their id.
         */
        public Builder defaults(PluginSource defaults) {
            this.defaults = Objects.requireNonNull(defaults);
            return this;
        }

        /**
         * Persistent local cache the framework owns and loads jars from; created if absent. Pick a directory
         * of the application's own (it may be shared by several instances of the same application).
         * Defaults to a temporary directory deleted on {@link PluginService#close()}, so every start is a
         * first start.
         */
        public Builder cacheDirectory(Path cacheDirectory) {
            this.cacheDirectory = Objects.requireNonNull(cacheDirectory);
            return this;
        }

        /**
         * How to choose among several implementations of a role. Defaults to
         * {@link ConflictResolver#standard()}: {@code @Replaces} wins, then the highest version.
         */
        public Builder conflictResolver(ConflictResolver conflictResolver) {
            this.conflictResolver = Objects.requireNonNull(conflictResolver);
            return this;
        }

        /**
         * Whether the application's own implementations of its roles (declared in its {@code META-INF/services})
         * take part next to the plugins' (see {@link PluginService#start()}). Default true; false for a service
         * that should see plugins only, for instance a test whose class path has role test doubles.
         */
        public Builder applicationImplementations(boolean include) {
            this.applicationImplementations = include;
            return this;
        }

        /** Makes a host service injectable ({@code @Inject T}) in plugins and in {@code create()}d objects. */
        public <T> Builder expose(Class<T> type, T instance) {
            exposed.put(Objects.requireNonNull(type), Objects.requireNonNull(instance));
            return this;
        }

        public PluginService build() {
            return new PluginService(this);
        }
    }
}
