/*
 * This file is part of Mixin, licensed under the MIT License (MIT).
 *
 * Copyright (c) SpongePowered <https://www.spongepowered.org>
 * Copyright (c) contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package org.spongepowered.asm.mixin.transformer;

import java.text.DecimalFormat;
import java.util.*;
import java.util.function.Consumer;

import org.spongepowered.asm.logging.Level;
import org.spongepowered.asm.logging.ILogger;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.MixinEnvironment.Option;
import org.spongepowered.asm.mixin.MixinEnvironment.Phase;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.CleanroomUtil;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler.ErrorAction;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.injection.InjectionPoint;
import org.spongepowered.asm.mixin.injection.selectors.ITargetSelectorDynamic;
import org.spongepowered.asm.mixin.transformer.ext.IExtension;
import org.spongepowered.asm.mixin.throwables.ClassAlreadyLoadedException;
import org.spongepowered.asm.mixin.throwables.MixinApplyError;
import org.spongepowered.asm.mixin.throwables.MixinError;
import org.spongepowered.asm.mixin.throwables.MixinException;
import org.spongepowered.asm.mixin.transformer.MixinConfig.IListener;
import org.spongepowered.asm.mixin.transformer.MixinCoprocessor.ProcessResult;
import org.spongepowered.asm.mixin.transformer.MixinInfo.Variant;
import org.spongepowered.asm.mixin.transformer.ext.Extensions;
import org.spongepowered.asm.mixin.transformer.ext.IHotSwap;
import org.spongepowered.asm.mixin.transformer.ext.extensions.ExtensionClassExporter;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError;
import org.spongepowered.asm.mixin.transformer.throwables.InvalidMixinException;
import org.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError;
import org.spongepowered.asm.mixin.transformer.throwables.ReEntrantTransformerError;
import org.spongepowered.asm.service.IMixinAuditTrail;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinInternalNote;
import org.spongepowered.asm.service.MixinService;
import org.spongepowered.asm.service.clean.ICleanMixinService;
import org.spongepowered.asm.util.Annotations;
import org.spongepowered.asm.util.PrettyPrinter;
import org.spongepowered.asm.util.ReEntranceLock;
import org.spongepowered.asm.util.perf.Profiler;
import org.spongepowered.asm.util.perf.Profiler.Section;

/**
 * Heart of the Mixin pipeline 
 */
public class MixinProcessor {

    /**
     * Phase during which an error occurred, delegates to functionality in
     * available handler
     */
    static enum ErrorPhase {
        /**
         * Error during initialisation of a MixinConfig
         */
        PREPARE {
            @Override
            ErrorAction onError(IMixinErrorHandler handler, String context, InvalidMixinException ex, IMixinInfo mixin, ErrorAction action) {
                try {
                    return handler.onPrepareError(mixin.getConfig(), ex, mixin, action);
                } catch (AbstractMethodError ame) {
                    // Catch if error handler is pre-0.5.4
                    return action;
                }
            }
            
            @Override
            protected String getContext(IMixinInfo mixin, String context) {
                return String.format("preparing %s in %s", mixin.getName(), context);
            }
        },
        /**
         * Error during application of a mixin to a target class
         */
        APPLY {
            @Override
            ErrorAction onError(IMixinErrorHandler handler, String context, InvalidMixinException ex, IMixinInfo mixin, ErrorAction action) {
                try {
                    return handler.onApplyError(context, ex, mixin, action);
                } catch (AbstractMethodError ame) {
                    // Catch if error handler is pre-0.5.4
                    return action;
                }
            }
            
            @Override
            protected String getContext(IMixinInfo mixin, String context) {
                return String.format("%s -> %s", mixin, context);
            }
        };
        
        /**
         * Human-readable name
         */
        private final String text;
        
        private ErrorPhase() {
            this.text = this.name().toLowerCase(Locale.ROOT);
        }
        
        abstract ErrorAction onError(IMixinErrorHandler handler, String context, InvalidMixinException ex, IMixinInfo mixin, ErrorAction action);

        protected abstract String getContext(IMixinInfo mixin, String context);

        public String getLogMessage(String context, InvalidMixinException ex, IMixinInfo mixin) {
            return String.format("Mixin %s for mod %s failed %s: %s %s", this.text, CleanroomUtil.getModId(mixin.getConfig()), this.getContext(mixin, context), ex.getClass().getName(), ex.getMessage());
        }

        public String getErrorMessage(IMixinInfo mixin, IMixinConfig config, Phase phase) {
            return String.format("Mixin [%s] from phase [%s] in config [%s] FAILED during %s", mixin, phase, config, this.name());
        }
        
    }

    /**
     * Log all the things
     */
    static final ILogger logger = MixinService.getService().getLogger("CleanMix");
    
    /**
     * Service 
     */
    private final IMixinService service = MixinService.getService();
    
    /**
     * All mixin configuration bundles
     */
    private final List<MixinConfig> configs = new ArrayList<MixinConfig>();
    private final Map<String, List<MixinConfig>> configsByTarget = new HashMap<>();
    private final Map<String, MixinConfig> configsByPackage = new HashMap<>();
    /**
     * Number of mixin classes seen per class name hash
     */
    private final Map<Integer, Integer> handlerClassCounts = new HashMap<>();
    
    /**
     * Re-entrance detector
     */
    private final ReEntranceLock lock;
    
    /**
     * Session ID, used as a check when parsing {@link MixinMerged} annotations
     * to prevent them being applied at compile time by people trying to
     * circumvent mixin application
     */
    private final String sessionId;

    /**
     * Whether the service keeps output across launches, which a stable session ID shows
     */
    private final boolean keepsOutput;
    
    /**
     * Processor extensions
     */
    private final Extensions extensions;
    
    /**
     * Hot-Swap agent
     */
    private final IHotSwap hotSwapper;
    
    /**
     * Postprocessor for passthrough 
     */
    private final MixinCoprocessors coprocessors = new MixinCoprocessors();
    
    /**
     * Profiler 
     */
    private final Profiler profiler;
    
    /**
     * Audit trail (if available); 
     */
    private final IMixinAuditTrail auditTrail;

    /**
     * Logging level for verbose messages
     */
    private Level verboseLoggingLevel = Level.DEBUG;

    /**
     * Handling an error state, do not process further mixins
     */
    private boolean errorState = false;

    private boolean reapplyingMixins;

    /**
     * Mixins applied to each target whose output can stand for applying them again, until taken
     */
    private final Map<String, List<String>> replayable = new HashMap<>();

    /**
     * Targets an apply error was reported for while their mixins applied
     */
    private final Set<String> failedTargets = new HashSet<>();

    /**
     * Guard against recursive config preparation
     */
    private boolean preparing = false;

    /**
     * ctor 
     */
    MixinProcessor(MixinEnvironment environment, Extensions extensions, IHotSwap hotSwapper, MixinCoprocessorNestHost nestHostCoprocessor) {
        this.lock = this.service.getReEntranceLock();
        String sessionId = this.service instanceof ICleanMixinService ? ((ICleanMixinService)this.service).getMixinSessionId() : null;
        if (sessionId != null && !sessionId.matches("(?s).*[0-9a-fA-F]{6}")) {
            throw new IllegalArgumentException("Mixin session ID must end in six hexadecimal digits");
        }
        this.sessionId = sessionId != null ? sessionId : UUID.randomUUID().toString();
        this.keepsOutput = sessionId != null;
        
        this.extensions = extensions;
        this.hotSwapper = hotSwapper;
        
        this.coprocessors.add(new MixinCoprocessorPassthrough());
        this.coprocessors.add(new MixinCoprocessorSyntheticInner());
        this.coprocessors.add(new MixinCoprocessorAccessor(this.sessionId));
        this.coprocessors.add(nestHostCoprocessor);
        
        this.profiler = Profiler.getProfiler("mixin");
        this.auditTrail = this.service.getAuditTrail();
    }

    /**
     * Force-load all classes targetted by mixins but not yet applied
     * 
     * @param environment current environment
     */
    public void audit(MixinEnvironment environment) {
        Set<String> unhandled = new HashSet<String>();
        
        for (MixinConfig config : this.configs) {
            unhandled.addAll(config.getUnhandledTargets());
        }

        ILogger auditLogger = MixinService.getService().getLogger("mixin.audit");

        for (String target : unhandled) {
            try {
                auditLogger.info("Force-loading class {}", target);
                this.service.getClassProvider().findClass(target, false);
            } catch (ClassNotFoundException ex) {
                auditLogger.error("Could not force-load " + target, ex);
            }
        }
        
        for (MixinConfig config : this.configs) {
            for (String target : config.getUnhandledTargets()) {
                ClassAlreadyLoadedException ex = new ClassAlreadyLoadedException(target + " was already classloaded");
                auditLogger.error("Could not force-load " + target, ex);
            }
        }
        
        if (environment.getOption(Option.DEBUG_PROFILER)) {
            Profiler.printAuditSummary();
        }
    }

    synchronized boolean applyMixins(MixinEnvironment environment, String name, ClassNode targetClassNode) {
        if (name == null || this.errorState) {
            return false;
        }
        
        Section mixinTimer = this.profiler.begin("mixin");
        boolean locked;
        
        try {
            locked = lockAndPrepare(environment, name);
        } catch (Throwable th) {
            mixinTimer.end();
            throw th;
        }
        
        boolean transformed = false;
        boolean completed = false;
        int synthetic = this.syntheticRequests();
        SortedSet<MixinInfo> mixins = new TreeSet<MixinInfo>();
        
        try {
            for (MixinConfig config : this.configsByTarget.getOrDefault(name, Collections.emptyList())) {
                if (config.hasMixinsFor(name)) {
                    // Get and sort mixins for the class
                    // Copied since a mixin failing validation removes itself from the config
                    for (MixinInfo mixin : new ArrayList<MixinInfo>(config.getMixinsFor(name))) {
                        if (mixin.shouldApplyMixin(name)) {
                            try {
                                if (mixin.validate()) {
                                    mixins.add(mixin);
                                }
                            } catch (InvalidMixinException ex) {
                                this.handleMixinApplyError(name, ex, environment);
                            }
                        }
                    }
                }
            }

            ProcessResult result = this.coprocessors.process(name, targetClassNode);
            transformed |= result.isTransformed();
            
            if (result.isPassthrough()) {
                for (MixinCoprocessor coprocessor : this.coprocessors) {
                    transformed |= coprocessor.postProcess(name, targetClassNode);
                }
                if (this.auditTrail != null) {
                    this.auditTrail.onPostProcess(name);
                }
                this.extensions.export(environment, name, false, targetClassNode);
                completed = true;
                return transformed;
            }

            MixinConfig packageOwnedByConfig = this.findPackageConfig(name);

            if (packageOwnedByConfig != null) {
                // AMS - Temp passthrough for injection points and dynamic selectors. Moving to service in 0.9
                ClassInfo targetInfo = ClassInfo.fromClassNode(targetClassNode);
                if (targetInfo.hasSuperClass(InjectionPoint.class) || targetInfo.hasSuperClass(ITargetSelectorDynamic.class)
                        || targetInfo.hasSuperClass(IExtension.class)) {
                    completed = true;
                    return transformed;
                }
                
                throw new IllegalClassLoadError(this.getInvalidClassError(name, targetClassNode, packageOwnedByConfig));
            }

            if (!mixins.isEmpty()) {
                // Re-entrance is "safe" as long as we don't need to apply any mixins, if there are mixins then we need to panic now
                if (locked) {
                    ReEntrantTransformerError error = new ReEntrantTransformerError("Re-entrance error.");
                    MixinProcessor.logger.warn("Re-entrance detected, this will cause serious problems.", error);
                    throw error;
                }

                if (this.hotSwapper != null) {
                    this.hotSwapper.registerTargetClass(name, targetClassNode);
                }

                try {
                    TargetClassContext context = new TargetClassContext(environment, this.extensions, this.sessionId, name, targetClassNode, mixins);
                    context.applyMixins();
                    
                    transformed |= this.coprocessors.postProcess(name, targetClassNode);

                    if (context.isExported()) {
                        this.extensions.export(environment, context.getClassName(), context.isExportForced(), context.getClassNode());
                    }
                    
                    for (InvalidMixinException suppressed : context.getSuppressedExceptions()) {
                        this.handleMixinApplyError(context.getClassName(), suppressed, environment);
                    }

                    transformed = true;
                } catch (InvalidMixinException th) {
                    this.dumpClassOnFailure(name, targetClassNode, environment);
                    this.handleMixinApplyError(name, th, environment);
                }
            } else {
                // No mixins, but still need to run postProcess stage of coprocessors
                if (this.coprocessors.postProcess(name, targetClassNode)) {
                    transformed = true;
                    this.extensions.export(environment, name, false, targetClassNode);
                }
            }
            completed = true;
        } catch (MixinTransformerError er) {
            throw er;
        } catch (Throwable th) {
            this.dumpClassOnFailure(name, targetClassNode, environment);
            throw new MixinTransformerError("An unexpected critical error was encountered", th);
        } finally {
            boolean failed = this.failedTargets.remove(name);
            if (this.keepsOutput && completed && !failed && this.hotSwapper == null && this.syntheticRequests() == synthetic) {
                this.recordReplayable(name, mixins);
            }
            this.lock.pop();
            mixinTimer.end();
        }
        return transformed;
    }

    private int syntheticRequests() {
        return ((SyntheticClassRegistry)this.extensions.getSyntheticClassRegistry()).requests();
    }

    private void recordReplayable(String name, SortedSet<MixinInfo> mixins) {
        List<String> names = new ArrayList<String>(mixins.size());
        for (MixinInfo mixin : mixins) {
            if (mixin.hasApplyHooks()) {
                return;
            }
            names.add(mixin.getClassName());
        }
        this.replayable.put(name, names);
    }

    /**
     * The mixins the last apply to {@code name} applied, in order, when its output can stand for applying them again.
     * The record is removed once taken.
     *
     * @return empty when no mixin applied. Null when the service gives no session ID, when no transform ran since the
     *      last take, or when the output can't stand for the apply, because the apply reported an error, used a
     *      synthetic class, or ran a plugin's preApply or postApply
     */
    synchronized List<String> takeReplayable(String name) {
        return this.replayable.remove(name);
    }

    /**
     * Stands output an earlier apply produced in for applying {@code mixins} to {@code name}, when the mixins that
     * apply now, asking each config's plugin, are the same. Targets are marked handled and mixins applied, and no
     * plugin's preApply or postApply runs.
     *
     * @return whether the mixins that apply now are {@code mixins}
     */
    synchronized boolean replayMixins(MixinEnvironment environment, String name, List<String> mixins) {
        // Hotswap agent needs original bytes, which only an apply registers
        if (name == null || this.errorState || this.hotSwapper != null) {
            return false;
        }
        boolean locked = this.lockAndPrepare(environment, name);
        try {
            if (locked) {
                return false;
            }
            SortedSet<MixinInfo> selected = new TreeSet<MixinInfo>();
            for (MixinConfig config : this.configsByTarget.getOrDefault(name, Collections.emptyList())) {
                if (config.hasMixinsFor(name)) {
                    for (MixinInfo mixin : config.getMixinsFor(name)) {
                        if (mixin.shouldApplyMixin(name)) {
                            selected.add(mixin);
                        }
                    }
                }
            }
            if (selected.size() != mixins.size()) {
                return false;
            }
            Iterator<String> recorded = mixins.iterator();
            for (MixinInfo mixin : selected) {
                if (!mixin.getClassName().equals(recorded.next()) || mixin.hasApplyHooks()) {
                    return false;
                }
            }
            for (MixinInfo mixin : selected) {
                mixin.replayApply(name);
            }
            return true;
        } finally {
            this.lock.pop();
        }
    }

    synchronized boolean couldTransformClass(MixinEnvironment environment, String name) {
        if (environment != MixinEnvironment.getCurrentEnvironment()) {
            throw new MixinException("Current environment must match the supplied environment");
        }

        if (name == null || this.errorState) {
            return false;
        }
        
        lockAndPrepare(environment, name);

        try {
            if (this.coprocessors.processingCouldTransform(name)) {
                return true;
            }

            if (this.findPackageConfig(name) != null) {
                return true;
            }
            for (MixinConfig config : this.configsByTarget.getOrDefault(name, Collections.emptyList())) {
                if (config.hasMixinsFor(name)) {
                    return true;
                }
            }

            return false;
        } finally {
            this.lock.pop();
        }
    }
    
    private MixinConfig findPackageConfig(String name) {
        if (this.configsByPackage.isEmpty()) {
            return null;
        }
        for (int end = name.lastIndexOf('.'); end >= 0; end = name.lastIndexOf('.', end - 1)) {
            MixinConfig config = this.configsByPackage.get(name.substring(0, end + 1));
            if (config != null) {
                return config;
            }
        }
        return null;
    }

    private boolean lockAndPrepare(MixinEnvironment environment, String name) {
        boolean locked = this.lock.push().check();

        if (!locked) {
            try {
                this.prepareNewConfigs(environment, false);
            } catch (Exception ex) {
                this.lock.pop();
                throw new MixinException(ex);
            } catch (Throwable th) {
                this.lock.pop();
                throw th;
            }
        }

        return locked;
    }

    private String getInvalidClassError(String name, ClassNode targetClassNode, MixinConfig ownedByConfig) {
        if (ownedByConfig.getClasses().contains(name)) {
            return String.format("Illegal classload request for %s. Mixin is defined in %s and cannot be referenced directly", name, ownedByConfig);
        }

        AnnotationNode mixin = Annotations.getInvisible(targetClassNode, Mixin.class);
        if (mixin != null) {
            Variant variant = MixinInfo.getVariant(targetClassNode);
            if (variant == Variant.ACCESSOR) {
                return String.format("Illegal classload request for accessor mixin %s. The mixin is missing from %s which owns "
                        + "package %s* and the mixin has not been applied.", name, ownedByConfig, ownedByConfig.getMixinPackage());
            }
        }

        return String.format("%s is in a defined mixin package %s* owned by %s and cannot be referenced directly",
                name, ownedByConfig.getMixinPackage(), ownedByConfig);
    }
    
    /**
     * Update a mixin class with new bytecode.
     *
     * @param mixinClass Name of the mixin
     * @param classNode New class
     * @return List of classes that need to be updated
     */
    public List<String> reload(String mixinClass, ClassNode classNode) {
        return this.reload(mixinClass, classNode, null);
    }

    synchronized List<String> reload(String mixinClass, ClassNode classNode, Consumer<List<String>> reapplyTargets) {
        if (this.lock.getDepth() > 0) {
            throw new MixinApplyError("Cannot reload mixin if re-entrant lock entered");
        }
        if (this.reapplyingMixins) {
            throw new MixinApplyError("Cannot reload a mixin while reapplying another");
        }
        this.reapplyingMixins = reapplyTargets != null;
        try {
            for (MixinConfig config : this.configs) {
                List<String> targets = config.reloadMixin(mixinClass, classNode, reapplyTargets);
                if (targets != null) {
                    return new ArrayList<>(targets);
                }
            }
            if (reapplyTargets != null) {
                throw new MixinApplyError("Cannot reload unknown mixin " + mixinClass);
            }
            return new ArrayList<>();
        } finally {
            this.reapplyingMixins = false;
        }
    }

    public synchronized void refresh() {
        this.service.offer(new MixinInternalNote("Refresh"));
        this.prepareNewConfigs(MixinEnvironment.getCurrentEnvironment(), true);
    }

    /**
     * Consume all pending configs from {@link Mixins#getConfigs()}.
     * Prepare them, and promote them into {@link #configs}.
     * Loops until no new configs appear.
     */
    private void prepareNewConfigs(MixinEnvironment environment, boolean explicitRefresh) {
        if (this.preparing) {
            return;
        }
        if (!explicitRefresh && !Mixins.hasReadyConfigs()) {
            return;
        }

        this.preparing = true;
        try {
            this.verboseLoggingLevel = environment.getOption(Option.DEBUG_VERBOSE) ? Level.INFO : Level.DEBUG;

            Profiler.setActive(true);
            Section prepareTimer = this.profiler.begin("prepare");

            this.extensions.select(environment);

            int totalMixins = 0;
            // Loop on what was actually consumed, not on the pending count
            // Configs whose phase has not been reached stay pending
            for (List<MixinConfig> batch = this.consumeConfigs(); !batch.isEmpty(); batch = this.consumeConfigs()) {
                totalMixins += this.prepareBatch(batch, environment);
            }

            prepareTimer.end();

            long elapsedMs = prepareTimer.getTime();
            double elapsedTime = prepareTimer.getSeconds();
            if (elapsedTime > 0.25D) {
                long loadTime = this.profiler.get("class.load").getTime();
                long transformTime = this.profiler.get("class.transform").getTime();
                long pluginTime = this.profiler.get("mixin.plugin").getTime();
                String elapsed = new DecimalFormat("###0.000").format(elapsedTime);
                String perMixinTime = new DecimalFormat("###0.0").format(((double)elapsedMs) / totalMixins);

                MixinProcessor.logger.log(this.verboseLoggingLevel, "Prepared {} mixins in {} sec ({}ms avg) ({}ms load, {}ms transform, {}ms plugin)",
                        totalMixins, elapsed, perMixinTime, loadTime, transformTime, pluginTime);
            }

            Profiler.setActive(environment.getOption(Option.DEBUG_PROFILER));
        } finally {
            this.preparing = false;
        }
    }

    /**
     * Drain the pending configs whose phase has been reached, initialize each, and return the batch for
     * preparation. Configs declaring a phase which is still ahead of us are left pending and picked up by a
     * later call.
     *
     * <p>Preparing a config reads the bytecode of every mixin it declares, through the loader's transformer
     * chain. Anything read before that chain is complete misses the transformers registered after.
     * On Forge most visibly {@code SideTransformer}, leaving a {@code @SideOnly} member in a mixin whose
     * target has correctly had it stripped. Since classloading a transformer re-enters this pipeline,
     * the first coremod transformer to be registered would otherwise pull every pending config through
     * preparation from inside {@code injectIntoClassLoader}, which is the earliest possible moment and the
     * worst one. A config which genuinely must be ready that early opts in with
     * {@code "target": "@env(PREINIT)"}.</p>
     */
    private List<MixinConfig> consumeConfigs() {
        List<MixinConfig> batch = new ArrayList<MixinConfig>();
        Set<Config> globalConfigs = Mixins.getConfigs();
        for (Config handle : new ArrayList<Config>(globalConfigs)) {
            try {
                MixinConfig config = handle.get();
                if (!config.getEnvironment().getPhase().hasReached()) {
                    continue;
                }
                globalConfigs.remove(handle);
                MixinProcessor.logger.log(this.verboseLoggingLevel, "Preparing config {}", config);
                config.onSelect();
                batch.add(config);
            } catch (Exception ex) {
                MixinProcessor.logger.warn(String.format("Failed to prepare mixin config: %s", handle), ex);
            }
        }
        Collections.sort(batch);
        return batch;
    }

    /**
     * Run the full preparation pipeline on a batch of configs, then promote
     * them into the active config list.
     */
    private int prepareBatch(List<MixinConfig> batch, MixinEnvironment environment) {
        int totalMixins = 0;
        List<MixinConfig> failed = new ArrayList<MixinConfig>();

        final IHotSwap hotSwapper = this.hotSwapper;
        for (MixinConfig config : batch) {
            for (MixinCoprocessor coprocessor : this.coprocessors) {
                config.addListener(coprocessor);
            }
            config.addListener(MixinInheritanceTracker.INSTANCE);
            if (hotSwapper != null) {
                config.addListener(new IListener() {
                    @Override
                    public void onPrepare(MixinInfo mixin) {
                        hotSwapper.registerMixinClass(mixin.getClassName());
                    }
                    @Override
                    public void onInit(MixinInfo mixin) {
                    }
                });
            }
        }

        for (MixinConfig config : batch) {
            try {
                MixinProcessor.logger.log(this.verboseLoggingLevel, "Preparing {} ({})", config, config.getDeclaredMixinCount());
                config.prepare(this.extensions);
                totalMixins += config.getMixinCount();
            } catch (InvalidMixinException ex) {
                if (!this.handleMixinPrepareError(config, ex, environment)) {
                    failed.add(config);
                }
            } catch (Exception ex) {
                String message = ex.getMessage();
                MixinProcessor.logger.error("Error encountered whilst initialising mixin config '" + config.getName() + "' from mod '" + CleanroomUtil.getModId(config) + "': " + message, ex);
                failed.add(config);
            }
        }
        batch.removeAll(failed);

        for (MixinConfig config : batch) {
            IMixinConfigPlugin plugin = config.getPlugin();
            if (plugin == null) {
                continue;
            }

            Set<String> otherTargets = new HashSet<String>();
            for (MixinConfig otherConfig : this.configs) {
                otherTargets.addAll(otherConfig.getTargets());
            }
            for (MixinConfig otherConfig : batch) {
                if (!otherConfig.equals(config)) {
                    otherTargets.addAll(otherConfig.getTargets());
                }
            }

            plugin.acceptTargets(config.getTargetsSet(), Collections.<String>unmodifiableSet(otherTargets));
        }

        for (MixinConfig config : batch) {
            try {
                config.preparePluginMixins(this.extensions);
            } catch (InvalidMixinException ex) {
                if (!this.handleMixinPrepareError(config, ex, environment)) {
                    failed.add(config);
                }
            } catch (Exception ex) {
                String message = ex.getMessage();
                MixinProcessor.logger.error("Error encountered during mixin config postInit step '" + config.getName() + "' from mod '" + CleanroomUtil.getModId(config) + "': " + message, ex);
                failed.add(config);
            }
        }
        batch.removeAll(failed);

        if (!batch.isEmpty()) {
            List<MixinInfo> mixins = new ArrayList<>();
            for (MixinConfig config : batch) {
                mixins.addAll(config.getMixins());
            }
            // Existing mixins keep their IDs when later configs are prepared.
            mixins.sort(Comparator.comparing(MixinInfo::getClassName));
            for (MixinInfo mixin : mixins) {
                int hash = mixin.getClassName().hashCode();
                int collisionIndex = this.handlerClassCounts.merge(hash, 1, Integer::sum) - 1;
                mixin.setHandlerClassUID(MethodMapper.getClassUID(hash, collisionIndex));
            }
            for (MixinConfig config : batch) {
                config.postInitialise();
            }
            this.configs.addAll(batch);
            Collections.sort(this.configs);
            this.configsByTarget.clear();
            this.configsByPackage.clear();
            for (MixinConfig config : this.configs) {
                if (!config.getMixinPackage().isEmpty()) {
                    this.configsByPackage.putIfAbsent(config.getMixinPackage(), config);
                }
                for (String target : config.getTargets()) {
                    this.configsByTarget.computeIfAbsent(target, key -> new ArrayList<>()).add(config);
                }
            }
        }

        return totalMixins;
    }

    private boolean handleMixinPrepareError(MixinConfig config, InvalidMixinException ex, MixinEnvironment environment) {
        try {
            this.handleMixinError(config.getName(), ex, environment, ErrorPhase.PREPARE);
            return true;
        } catch (MixinError | InvalidMixinException er) {
            MixinProcessor.logger.error("Mixin config {} from mod {} failed to prepare, the config's mixins will not be applied",
                    config, CleanroomUtil.getModId(config));
            return false;
        }
    }
    
    private void handleMixinApplyError(String targetClass, InvalidMixinException ex, MixinEnvironment environment) throws MixinApplyError {
        if (this.reapplyingMixins) {
            throw new MixinApplyError("Error reapplying mixins to " + targetClass, ex);
        }
        this.failedTargets.add(targetClass);
        this.handleMixinError(targetClass, ex, environment, ErrorPhase.APPLY);
    }

    private void handleMixinError(String context, InvalidMixinException ex, MixinEnvironment environment, ErrorPhase errorPhase) throws Error {
        this.errorState = true;
        
        IMixinInfo mixin = ex.getMixin();
        
        if (mixin == null) {
            MixinProcessor.logger.error("InvalidMixinException has no mixin!", ex);
            throw ex;
        }
        
        IMixinConfig config = mixin.getConfig();
        Phase phase = mixin.getPhase();
        ErrorAction action = config.isRequired() ? ErrorAction.ERROR : ErrorAction.WARN;
        
        if (environment.getOption(Option.DEBUG_VERBOSE)) {
            new PrettyPrinter()
                .wrapTo(160)
                .add("Invalid Mixin").centre()
                .hr('-')
                .kvWidth(10)
                .kv("Action", errorPhase.name())
                .kv("Mixin", mixin.getClassName())
                .kv("Config", config.getName())
                .kv("ModId", CleanroomUtil.getModId(config))
                .kv("Phase", phase)
                .hr('-')
                .add("    %s", ex.getClass().getName())
                .hr('-')
                .addWrapped("    %s", ex.getMessage())
                .hr('-')
                .add(ex, 8)
                .log(action.logLevel);
        }
    
        for (IMixinErrorHandler handler : this.getErrorHandlers(mixin.getPhase())) {
            ErrorAction newAction = errorPhase.onError(handler, context, ex, mixin, action);
            if (newAction != null) {
                action = newAction;
            }
        }
        
        MixinProcessor.logger.log(action.logLevel, errorPhase.getLogMessage(context, ex, mixin), ex);
        
        this.errorState = false;

        if (action == ErrorAction.ERROR) {
            throw new MixinApplyError(errorPhase.getErrorMessage(mixin, config, phase), ex);
        }
    }

    private List<IMixinErrorHandler> getErrorHandlers(Phase phase) {
        List<IMixinErrorHandler> handlers = new ArrayList<IMixinErrorHandler>();
        
        for (String handlerClassName : Mixins.getErrorHandlerClasses()) {
            try {
                MixinProcessor.logger.info("Instancing error handler class {}", handlerClassName);
                Class<?> handlerClass = this.service.getClassProvider().findClass(handlerClassName, true);
                IMixinErrorHandler handler = (IMixinErrorHandler)handlerClass.getDeclaredConstructor().newInstance();
                if (handler != null) {
                    handlers.add(handler);
                }
            } catch (Throwable th) {
                // skip bad handlers
            }
        }
        
        return handlers;
    }

    private void dumpClassOnFailure(String className, ClassNode classNode, MixinEnvironment env) {
        if (env.getOption(Option.DUMP_TARGET_ON_FAILURE)) {
            ExtensionClassExporter exporter = this.extensions.<ExtensionClassExporter>getExtension(ExtensionClassExporter.class);
            exporter.dumpClass(className.replace('.', '/') + ".target", classNode);
        }
    }

    // Retarded (or outdated) mods section:

    @Deprecated
    private void checkSelect(MixinEnvironment environment) {
    }

    @Deprecated
    private void select(MixinEnvironment environment) {
    }

    @Deprecated
    private void selectConfigs(MixinEnvironment environment) {
    }

    @Deprecated
    private void prepareConfigs(MixinEnvironment environment) {
    }

    @Deprecated
    private void prepareConfigs(MixinEnvironment environment, Extensions extensions) {
    }

}
