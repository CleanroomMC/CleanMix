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

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.AbstractList;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import org.spongepowered.asm.logging.Level;
import org.spongepowered.asm.logging.ILogger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.MixinEnvironment.Option;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.ClassInfo.Member.Type;
import org.spongepowered.asm.mixin.transformer.MixinInfo.MixinClassNode;
import org.spongepowered.asm.service.MixinService;
import org.spongepowered.asm.service.clean.ClassMembers;
import org.spongepowered.asm.service.clean.ClassMetadata;
import org.spongepowered.asm.service.clean.ICleanMixinService;
import org.spongepowered.asm.service.clean.InternSource;
import org.spongepowered.asm.util.Annotations;
import org.spongepowered.asm.util.Bytecode;
import org.spongepowered.asm.util.ClassSignature;
import org.spongepowered.asm.util.LanguageFeatures;
import org.spongepowered.asm.util.Locals;
import org.spongepowered.asm.util.asm.ClassNodeAdapter;
import org.spongepowered.asm.util.perf.Profiler;
import org.spongepowered.asm.util.perf.Profiler.Section;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

/**
 * Information about a class, used as a way of keeping track of class hierarchy
 * information needed to support more complex mixin behaviour such as detached
 * superclass and mixin inheritance.
 */
public final class ClassInfo {

    /**
     * Include <tt>private</tt> members when running a member search
     */
    public static final int INCLUDE_PRIVATE = Opcodes.ACC_PRIVATE;

    /**
     * Include <tt>static</tt> members when running a member search
     */
    public static final int INCLUDE_STATIC = Opcodes.ACC_STATIC;

    /**
     * Include <tt>private</tt> <b>and</b> <tt>static</tt> members when running
     * a member search
     */
    public static final int INCLUDE_ALL = ClassInfo.INCLUDE_PRIVATE | ClassInfo.INCLUDE_STATIC;
    
    /**
     * Include instance and class initialisers when running a method search 
     */
    public static final int INCLUDE_INITIALISERS = 0x40000;
    
    /**
     * Search type for the findInHierarchy methods, replaces a boolean flag
     * which made calling code difficult to read
     */
    public static enum SearchType {
        
        /**
         * Include this class when searching in the hierarchy
         */
        ALL_CLASSES,
        
        /**
         * Only walk the superclasses when searching the hierarchy 
         */
        SUPER_CLASSES_ONLY
        
    }
    
    /**
     * When using {@link ClassInfo#forType ClassInfo.forType}, determines
     * whether an array type should be returned as declared (eg. as <tt>Object
     * </tt>) or whether the element type should be returned instead.
     */
    public static enum TypeLookup {
        
        /**
         * Return the type as declared in the descriptor. This means that array
         * types will be treated <tt>Object</tt> for the purposes of type
         * hierarchy lookups returning the correct member methods.
         */
        DECLARED_TYPE,
        
        /**
         * Legacy behaviour. A lookup by type will return the element type. 
         */
        ELEMENT_TYPE
        
    }

    /**
     * <p>To all intents and purposes, the "real" class hierarchy and the mixin
     * class hierarchy exist in parallel, this means that for some hierarchy
     * validation operations we need to walk <em>across</em> to the other
     * hierarchy in order to allow meaningful validation to occur.</p>
     *
     * <p>This enum defines the type of traversal operations which are allowed
     * for a particular lookup.</p>
     *
     * <p>Each traversal type has a <code>next</code> property which defines
     * the traversal type to use on the <em>next</em> step of the hierarchy
     * validation. For example, the type {@link #IMMEDIATE} which requires an
     * immediate match falls through to {@link #NONE} on the next step, which
     * prevents further traversals from occurring in the lookup.</p>
     */
    public static enum Traversal {

        /**
         * No traversals are allowed.
         */
        NONE(null, false, SearchType.SUPER_CLASSES_ONLY),

        /**
         * Traversal is allowed at all stages.
         */
        ALL(null, true, SearchType.ALL_CLASSES),

        /**
         * Traversal is allowed at the bottom of the hierarchy but no further.
         */
        IMMEDIATE(Traversal.NONE, true, SearchType.SUPER_CLASSES_ONLY),

        /**
         * Traversal is allowed only on superclasses and not at the bottom of
         * the hierarchy.
         */
        SUPER(Traversal.ALL, false, SearchType.SUPER_CLASSES_ONLY);

        private final Traversal next;

        private final boolean traverse;
        
        private final SearchType searchType;

        private Traversal(Traversal next, boolean traverse, SearchType searchType) {
            this.next = next != null ? next : this;
            this.traverse = traverse;
            this.searchType = searchType;
        }

        /**
         * Return the next traversal type for this traversal type
         */
        public Traversal next() {
            return this.next;
        }

        /**
         * Return whether this traversal type allows traversal
         */
        public boolean canTraverse() {
            return this.traverse;
        }
        
        public SearchType getSearchType() {
            return this.searchType;
        }

    }

    /**
     * Information about frames in a method
     */
    public static class FrameData {

        private static final String[] FRAMETYPES = { "NEW", "FULL", "APPEND", "CHOP", "SAME", "SAME1" };

        /**
         * Frame index
         */
        public final int index;

        /**
         * Frame type
         */
        public final int type;

        /**
         * Frame local count
         */
        public final int locals;
        
        /**
         * Frame local size 
         */
        public final int size;

        /**
         * Fabric: non-adjusted frame size for legacy support
         */
        public final int rawSize;

        FrameData(int index, int type, int locals, int size) {
            this.index = index;
            this.type = type;
            this.locals = locals;
            this.size = size;
            this.rawSize = size;
        }

        FrameData(int index, FrameNode frameNode, int initialFrameSize) {
            this.index = index;
            this.type = frameNode.type;
            this.locals = frameNode.local != null ? frameNode.local.size() : 0;
            this.rawSize = Locals.computeFrameSize(frameNode, 0);
            this.size = Math.max(rawSize, initialFrameSize);
        }

        /* (non-Javadoc)
         * @see java.lang.Object#toString()
         */
        @Override
        public String toString() {
            return String.format("FrameData[index=%d, type=%s, locals=%d size=%d]", this.index, FrameData.FRAMETYPES[this.type + 1], this.locals,
                    this.size);
        }
    }
    
    /**
     * Information about a member in this class
     */
    abstract static class Member {

        /**
         * Member type
         */
        static enum Type {
            METHOD,
            FIELD
        }

        /*
         * Member state bits, stored above the access flags, which ASM fills
         * up to bit 17 with its pseudo-flags
         */
        static final int INJECTED = 1 << 24;
        static final int DECORATED_FINAL = 1 << 25;
        static final int DECORATED_MUTABLE = 1 << 26;
        static final int UNIQUE = 1 << 27;
        static final int ACCESSOR = 1 << 28;
        static final int CONFORMED = 1 << 29;

        private static final int STATE = Member.INJECTED | Member.DECORATED_FINAL | Member.DECORATED_MUTABLE
                | Member.UNIQUE | Member.ACCESSOR | Member.CONFORMED;

        /**
         * Name and descriptor after a rename or remap. Immutable so that
         * cloned members can share it.
         */
        private static final class Current {

            final String name;

            final String desc;

            /**
             * Declaring mixin of an injector handler whose name differs per
             * target, otherwise null. Held here as only renamed members need it
             */
            final MixinInfo handlerMixin;

            Current(String name, String desc, MixinInfo handlerMixin) {
                this.name = name;
                this.desc = desc;
                this.handlerMixin = handlerMixin;
            }

        }

        /**
         * The original name of the member
         */
        private final String memberName;

        /**
         * The member's signature
         */
        private final String memberDesc;

        /**
         * Access modifiers, plus the state bits
         */
        private int flags;

        /**
         * Null when the name and descriptor match the originals
         */
        private Current current;

        protected Member(Member member) {
            this(member.memberName, member.memberDesc, member.getAccess(), false);
            this.current = member.current;
            this.flags |= member.flags & (Member.INJECTED | Member.UNIQUE);
        }

        protected Member(String name, String desc, int access) {
            this(name, desc, access, false);
        }

        protected Member(String name, String desc, int access, boolean injected) {
            this.memberName = ClassInfo.interner.apply(name);
            this.memberDesc = ClassInfo.interner.apply(desc);
            this.flags = access;
            this.setFlag(Member.INJECTED, injected);
        }

        /**
         * Takes the name and descriptor as they are, already interned by
         * {@link Members}
         */
        Member(int flags, String name, String desc) {
            this.memberName = name;
            this.memberDesc = desc;
            this.flags = flags;
        }

        public String getOriginalName() {
            return this.memberName;
        }

        public String getName() {
            return this.current != null ? this.current.name : this.memberName;
        }

        public String getOriginalDesc() {
            return this.memberDesc;
        }

        public String getDesc() {
            return this.current != null ? this.current.desc : this.memberDesc;
        }
        
        final MixinInfo getHandlerMixin() {
            return this.current != null ? this.current.handlerMixin : null;
        }

        final void setHandlerMixin(MixinInfo handlerMixin) {
            if (this.current != null) {
                this.current = new Current(this.current.name, this.current.desc, handlerMixin);
            }
        }

        final boolean hasFlag(int flag) {
            return (this.flags & flag) != 0;
        }

        final void setFlag(int flag, boolean value) {
            this.flags = value ? this.flags | flag : this.flags & ~flag;
        }

        public boolean isInjected() {
            return this.hasFlag(Member.INJECTED);
        }

        public boolean isRenamed() {
            return !this.getName().equals(this.memberName);
        }

        public boolean isRemapped() {
            return !this.getDesc().equals(this.memberDesc);
        }
        
        public boolean isPrivate() {
            return (this.flags & Opcodes.ACC_PRIVATE) != 0;
        }

        public boolean isStatic() {
            return (this.flags & Opcodes.ACC_STATIC) != 0;
        }

        public boolean isAbstract() {
            return (this.flags & Opcodes.ACC_ABSTRACT) != 0;
        }

        public boolean isFinal() {
            return (this.flags & Opcodes.ACC_FINAL) != 0;
        }
        
        public boolean isSynthetic() {
            return (this.flags & Opcodes.ACC_SYNTHETIC) != 0;
        }
        
        public boolean isUnique() {
            return this.hasFlag(Member.UNIQUE);
        }
        
        public void setUnique(boolean unique) {
            this.setFlag(Member.UNIQUE, unique);
        }

        public boolean isDecoratedFinal() {
            return this.hasFlag(Member.DECORATED_FINAL);
        }
        
        public boolean isDecoratedMutable() {
            return this.hasFlag(Member.DECORATED_MUTABLE);
        }

        protected void setDecoratedFinal(boolean decoratedFinal, boolean decoratedMutable) {
            this.setFlag(Member.DECORATED_FINAL, decoratedFinal);
            this.setFlag(Member.DECORATED_MUTABLE, decoratedMutable);
        }
            
        public boolean matchesFlags(int flags) {
            return Member.matchesFlags(this.flags, flags);
        }

        static boolean matchesFlags(int access, int flags) {
            return (((~access | (flags & ClassInfo.INCLUDE_PRIVATE)) & ClassInfo.INCLUDE_PRIVATE) != 0
                 && ((~access | (flags & ClassInfo.INCLUDE_STATIC)) & ClassInfo.INCLUDE_STATIC) != 0);
        }

        // Abstract because this has to be static in order to contain the enum
        public abstract ClassInfo getOwner();
        
        public ClassInfo getImplementor() {
            return this.getOwner();
        }

        public int getAccess() {
            return this.flags & ~Member.STATE;
        }

        /**
         * @param name new name
         * @return the passed-in argument, for fluency
         */
        public String renameTo(String name) {
            if (!Objects.equals(name, this.getName())) {
                String desc = this.getDesc();
                this.current = this.memberName.equals(name) && this.memberDesc.equals(desc) ? null : new Current(name, desc, null);
            }
            return name;
        }
        
        public String remapTo(String desc) {
            if (!Objects.equals(desc, this.getDesc())) {
                String name = this.getName();
                this.current = this.memberName.equals(name) && this.memberDesc.equals(desc) ? null : new Current(name, desc, this.getHandlerMixin());
            }
            return desc;
        }

        public boolean equals(String name, String desc) {
            return (this.memberName.equals(name) || this.getName().equals(name))
                    && (this.memberDesc.equals(desc) || this.getDesc().equals(desc));
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof Member)) {
                return false;
            }

            Member other = (Member)obj;
            return other.memberName.equals(this.memberName) && other.memberDesc.equals(this.memberDesc);
        }

        @Override
        public int hashCode() {
            return 31 * this.memberName.hashCode() + this.memberDesc.hashCode();
        }

        @Override
        public String toString() {
            return String.format(this.getDisplayFormat(), this.memberName, this.memberDesc);
        }

        protected String getDisplayFormat() {
            return "%s%s";
        }
        
    }

    /**
     * A method
     */
    public class Method extends Member {

        private List<FrameData> frames;

        public Method(Member member) {
            super(member);
            this.frames = member instanceof Method ? ((Method)member).framesForCopy() : null;
        }

        public Method(MethodNode method) {
            this(method, false);
        }

        @SuppressWarnings("unchecked")
        public Method(MethodNode method, boolean injected) {
            super(method.name, method.desc, method.access, injected);
            this.frames = ClassInfo.gatherFrames(method);
            this.setUnique(Annotations.getVisible(method, Unique.class) != null);
            this.setFlag(Member.ACCESSOR, Annotations.getSingleVisible(method, Accessor.class, Invoker.class) != null);
            boolean decoratedFinal = Annotations.getVisible(method, Final.class) != null;
            boolean decoratedMutable = Annotations.getVisible(method, Mutable.class) != null;
            this.setDecoratedFinal(decoratedFinal, decoratedMutable);
        }

        public Method(String name, String desc) {
            super(name, desc, Opcodes.ACC_PUBLIC, false);
            this.frames = null;
        }

        public Method(String name, String desc, int access) {
            super(name, desc, access, false);
            this.frames = null;
        }

        public Method(String name, String desc, int access, boolean injected) {
            super(name, desc, access, injected);
            this.frames = null;
        }

        Method(int access, String name, String desc, List<FrameData> frames) {
            super(access, name, desc);
            this.frames = frames;
        }

        public List<FrameData> getFrames() {
            return this.mutableFrames();
        }

        private synchronized List<FrameData> mutableFrames() {
            if (this.frames instanceof UnreadFrames) {
                Method from = ((UnreadFrames)this.frames).from;
                this.frames = from != null ? from.mutableFrames()
                        : ClassInfo.this.readFrames(this.getOriginalName(), this.getOriginalDesc());
            }
            if (this.frames == ClassInfo.EMPTY_FRAMES) {
                this.frames = new ArrayList<FrameData>();
            }
            return this.frames;
        }

        /**
         * A copy reads unread frames from this method, so they come from the
         * class that declares it
         */
        private synchronized List<FrameData> framesForCopy() {
            return this.frames instanceof UnreadFrames ? new UnreadFrames(this) : this.mutableFrames();
        }

        @Override
        public ClassInfo getOwner() {
            return ClassInfo.this;
        }

        public boolean isAccessor() {
            return this.hasFlag(Member.ACCESSOR);
        }
        
        public boolean isConformed() {
            return this.hasFlag(Member.CONFORMED);
        }

        String getName(ClassInfo target, boolean superCall) {
            MixinInfo handlerMixin = this.getHandlerMixin();
            return handlerMixin != null ? MethodMapper.getTargetHandlerName(handlerMixin, this.getName(), target, superCall) : this.getName();
        }

        void inheritName(Method parent) {
            this.renameTo(parent.getName());
            this.setHandlerMixin(parent.getHandlerMixin());
        }
        
        @Override
        public String renameTo(String name) {
            this.setFlag(Member.CONFORMED, false);
            return super.renameTo(name);
        }

        /**
         * @param name new name
         * @return the passed-in argument, for fluency
         */
        public String conform(String name) {
            boolean nameChanged = !name.equals(this.getName());
            if (this.isConformed() && nameChanged) {
                throw new IllegalStateException("Method " + this + " was already conformed. Original= " + this.getOriginalName()
                        + " Current=" + this.getName() + " New=" + name);
            }
            if (nameChanged) {
                this.renameTo(name);
                this.setFlag(Member.CONFORMED, true);
            }
            return name;
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof Method)) {
                return false;
            }

            return super.equals(obj);
        }
        
    }
    
    /**
     * A method resolved in an interface <em>via</em> a class, return the member
     * wrapped so that the implementing class can be retrieved.
     */
    public class InterfaceMethod extends Method {
        
        private final ClassInfo owner;

        public InterfaceMethod(Member member) {
            super(member);
            this.owner = member.getOwner();
        }
        
        @Override
        public ClassInfo getOwner() {
            return this.owner;
        }
        
        @Override
        public ClassInfo getImplementor() {
            return ClassInfo.this;
        }
        
    }

    /**
     * A field
     */
    public class Field extends Member {

        public Field(Member member) {
            super(member);
        }

        public Field(FieldNode field) {
            this(field, false);
        }

        public Field(FieldNode field, boolean injected) {
            super(field.name, field.desc, field.access, injected);
            
            this.setUnique(Annotations.getVisible(field, Unique.class) != null);
            
            if (Annotations.getVisible(field, Shadow.class) != null) {
                boolean decoratedFinal = Annotations.getVisible(field, Final.class) != null;
                boolean decoratedMutable = Annotations.getVisible(field, Mutable.class) != null;
                this.setDecoratedFinal(decoratedFinal, decoratedMutable);
            }
        }

        public Field(String name, String desc, int access) {
            super(name, desc, access, false);
        }

        public Field(String name, String desc, int access, boolean injected) {
            super(name, desc, access, injected);
        }

        Field(int access, String name, String desc) {
            super(access, name, desc);
        }

        @Override
        public ClassInfo getOwner() {
            return ClassInfo.this;
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof Field)) {
                return false;
            }

            return super.equals(obj);
        }
        
        @Override
        protected String getDisplayFormat() {
            return "%s:%s";
        }
    }

    static final ILogger logger = MixinService.getService().getLogger("CleanMix");
    
    static final Profiler profiler = Profiler.getProfiler("meta");

    /**
     * Must be initialised before {@link #OBJECT}, whose members intern their names
     */
    static final UnaryOperator<String> interner = MixinService.getService() instanceof ICleanMixinService
            ? ((ICleanMixinService) MixinService.getService()).getStringInterner(InternSource.CLASS_INFO)
            : UnaryOperator.<String>identity();

    static final String JAVA_LANG_OBJECT = "java/lang/Object";

    static final List<FrameData> EMPTY_FRAMES = Collections.emptyList();

    static final List<FrameData> UNREAD_FRAMES = new UnreadFrames(null);

    private static final int[] EMPTY_INTS = new int[0];

    private static final String[] EMPTY_STRINGS = new String[0];

    @SuppressWarnings("unchecked")
    private static final List<FrameData>[] EMPTY_FRAME_LISTS = (List<FrameData>[])new List<?>[0];

    /**
     * Marker for a signature nobody has looked at yet, so {@link #signature}
     * can tell unknown apart from known absent (null)
     */
    private static final Object UNKNOWN_SIGNATURE = new Object();

    /**
     * Set when the header came from a {@link Class} rather than a class file
     */
    private static final int FROM_REFLECTION = 1 << 27;

    /**
     * Frames of a declared method, read from the owner's bytecode on first
     * request
     */
    private static final class UnreadFrames extends AbstractList<FrameData> {

        /**
         * The method a copy reads them from, null to read the owner's bytecode
         */
        final Method from;

        UnreadFrames(Method from) {
            this.from = from;
        }

        @Override
        public FrameData get(int index) {
            throw new IndexOutOfBoundsException();
        }

        @Override
        public int size() {
            return 0;
        }

    }

    /**
     * Loading and parsing classes is expensive, so keep a cache of all the
     * information we generate
     */
    private static final Map<String, ClassInfo> cache = new HashMap<String, ClassInfo>();

    static final ClassInfo OBJECT = new ClassInfo();

    /**
     * Number of times a placeholder ClassInfo has been replaced by the metadata
     * for the mixin it turned out to describe.
     *
     * @see #fromClassNode
     */
    private static final AtomicInteger mixinUpgrades = new AtomicInteger();

    static {
        ClassInfo.cache.put(ClassInfo.JAVA_LANG_OBJECT, ClassInfo.OBJECT);
    }

    /**
     * Set on inner classes
     *
     * <p>Stored above the access flags, which ASM fills up to bit 17
     * with its pseudo-flags.</p>
     */
    static final int INNER = 1 << 30;

    /**
     * Set if this is not an inner class, or is an inner class that does not
     * reference its outer class
     */
    static final int PROBABLY_STATIC = 1 << 29;

    /**
     * Records the class declaration's interface bit before inner-class access overrides it
     */
    static final int INTERFACE = 1 << 28;

    /**
     * Internal flags stored on {@link #flags}, masked out of {@link #getAccess}
     */
    private static final int INTERNAL_FLAGS = ClassInfo.INNER | ClassInfo.PROBABLY_STATIC | ClassInfo.INTERFACE | ClassInfo.FROM_REFLECTION;

    /**
     * Class name (binary name)
     */
    private final String name;

    /**
     * Superclass name (binary name), null for java/lang/Object and module-info
     */
    private final String superName;

    /**
     * Outer class name, null when this is not an inner class
     */
    private final String outerName;

    /**
     * Access flags, plus {@link #INNER}, {@link #PROBABLY_STATIC}, {@link #INTERFACE} and {@link #FROM_REFLECTION}
     */
    private final int flags;

    /**
     * Declared interfaces, replaced rather than appended to
     */
    private volatile String[] interfaces;

    /**
     * Declared nest attributes, null when the class declares none
     */
    private final Nest nest;

    /**
     * Superclass reference, not initialised until required
     */
    private ClassInfo superClass;

    private int referencesGeneration;

    /**
     * Null when the class is known to declare no signature,
     * {@link #UNKNOWN_SIGNATURE} when nobody has looked, a String once read
     * but not yet parsed, a {@link ClassSignature} once resolved
     */
    private volatile Object signature;

    /**
     * Declared members, null until first needed on classes built from
     * {@link ClassMetadata} or {@link Class}
     */
    private volatile Members members;

    /**
     * Mixin and target state, which most classes never need
     */
    private volatile Role role;

    static class Role {

        /**
         * Mixin info if this class is a mixin itself
         */
        MixinInfo mixin;

        /**
         * Mixins which target this class
         */
        Set<MixinInfo> mixins;

        /**
         * Mixins which have been applied this class
         */
        Set<MixinInfo> appliedMixins;

        MethodMapper methodMapper;

    }

    /**
     * Declared nest attributes
     */
    private static final class Nest {

        final String host;

        final String[] members;

        Nest(String host, String[] members) {
            this.host = host;
            this.members = members;
        }

    }

    /**
     * A class's declared fields and methods as flat parallel arrays, with
     * member objects built on demand so each member keeps one object across
     * renames and remaps
     */
    private static final class Members {

        static final Members EMPTY = new Members(EMPTY_INTS, EMPTY_STRINGS, EMPTY_STRINGS, EMPTY_INTS, EMPTY_STRINGS, EMPTY_STRINGS);

        final int[] fieldAccess;

        final String[] fieldNames;

        final String[] fieldDescs;

        final int[] methodAccess;

        final String[] methodNames;

        final String[] methodDescs;

        Method[] methods;

        Field[] fields;

        List<Method> addedMethods;

        List<Field> addedFields;

        List<FrameData>[] methodFrames;

        Members(int[] fieldAccess, String[] fieldNames, String[] fieldDescs, int[] methodAccess, String[] methodNames,
                String[] methodDescs) {
            this.fieldAccess = fieldAccess;
            this.fieldNames = fieldNames;
            this.fieldDescs = fieldDescs;
            this.methodAccess = methodAccess;
            this.methodNames = methodNames;
            this.methodDescs = methodDescs;
        }

        /**
         * The members of {@link Object}, which nobody reads from bytecode
         */
        static Members forObject() {
            String[] names = {
                "<init>", "getClass", "hashCode", "equals", "clone", "toString", "notify", "notifyAll", "wait", "wait",
                "wait", "finalize"
            };
            String[] descs = {
                "()V", "()Ljava/lang/Class;", "()I", "(Ljava/lang/Object;)Z", "()Ljava/lang/Object;", "()Ljava/lang/String;",
                "()V", "()V", "(J)V", "(JI)V", "()V", "()V"
            };
            int[] access = new int[names.length];
            Arrays.fill(access, Opcodes.ACC_PUBLIC);
            for (int i = 0; i < names.length; i++) {
                names[i] = ClassInfo.interner.apply(names[i]);
                descs[i] = ClassInfo.interner.apply(descs[i]);
            }
            return new Members(EMPTY_INTS, EMPTY_STRINGS, EMPTY_STRINGS, access, names, descs);
        }

        static Members fromClassMembers(ClassMembers classMembers) {
            ClassMembers.Table fields = classMembers.getFields();
            ClassMembers.Table methods = classMembers.getMethods();
            if (fields.size() == 0 && methods.size() == 0) {
                return Members.EMPTY;
            }
            int[] fieldAccess = fields.size() > 0 ? new int[fields.size()] : EMPTY_INTS;
            String[] fieldNames = fields.size() > 0 ? new String[fields.size()] : EMPTY_STRINGS;
            String[] fieldDescs = fields.size() > 0 ? new String[fields.size()] : EMPTY_STRINGS;
            Members.copy(fields, fieldAccess, fieldNames, fieldDescs);
            int[] methodAccess = methods.size() > 0 ? new int[methods.size()] : EMPTY_INTS;
            String[] methodNames = methods.size() > 0 ? new String[methods.size()] : EMPTY_STRINGS;
            String[] methodDescs = methods.size() > 0 ? new String[methods.size()] : EMPTY_STRINGS;
            Members.copy(methods, methodAccess, methodNames, methodDescs);
            return new Members(fieldAccess, fieldNames, fieldDescs, methodAccess, methodNames, methodDescs);
        }

        private static void copy(ClassMembers.Table table, int[] access, String[] names, String[] descs) {
            for (int i = 0; i < names.length; i++) {
                access[i] = table.getAccess(i);
                names[i] = ClassInfo.interner.apply(table.getName(i));
                descs[i] = ClassInfo.interner.apply(table.getDesc(i));
            }
        }

        @SuppressWarnings("unchecked")
        static Members fromClassNode(ClassNode classNode, boolean isMixin) {
            if (classNode.fields.isEmpty() && classNode.methods.isEmpty()) {
                return Members.EMPTY;
            }
            int[] fieldAccess = classNode.fields.isEmpty() ? ClassInfo.EMPTY_INTS : new int[classNode.fields.size()];
            String[] fieldNames = classNode.fields.isEmpty() ? ClassInfo.EMPTY_STRINGS : new String[fieldAccess.length];
            String[] fieldDescs = classNode.fields.isEmpty() ? ClassInfo.EMPTY_STRINGS : new String[fieldAccess.length];
            int index = 0;
            for (FieldNode field : classNode.fields) {
                int flags = field.access;
                if (isMixin) {
                    flags |= Member.INJECTED;
                }
                if (field.visibleAnnotations != null && !field.visibleAnnotations.isEmpty()) {
                    if (Annotations.getVisible(field, Unique.class) != null) {
                        flags |= Member.UNIQUE;
                    }
                    if (Annotations.getVisible(field, Shadow.class) != null) {
                        if (Annotations.getVisible(field, Final.class) != null) {
                            flags |= Member.DECORATED_FINAL;
                        }
                        if (Annotations.getVisible(field, Mutable.class) != null) {
                            flags |= Member.DECORATED_MUTABLE;
                        }
                    }
                }
                fieldAccess[index] = flags;
                fieldNames[index] = ClassInfo.interner.apply(field.name);
                fieldDescs[index] = ClassInfo.interner.apply(field.desc);
                index++;
            }
            int[] methodAccess = classNode.methods.isEmpty() ? ClassInfo.EMPTY_INTS : new int[classNode.methods.size()];
            String[] methodNames = classNode.methods.isEmpty() ? ClassInfo.EMPTY_STRINGS : new String[methodAccess.length];
            String[] methodDescs = classNode.methods.isEmpty() ? ClassInfo.EMPTY_STRINGS : new String[methodAccess.length];
            index = 0;
            for (MethodNode method : classNode.methods) {
                int flags = method.access;
                if (isMixin) {
                    flags |= Member.INJECTED;
                }
                if (method.visibleAnnotations != null && !method.visibleAnnotations.isEmpty()) {
                    if (Annotations.getVisible(method, Unique.class) != null) {
                        flags |= Member.UNIQUE;
                    }
                    if (Annotations.getSingleVisible(method, Accessor.class, Invoker.class) != null) {
                        flags |= Member.ACCESSOR;
                    }
                    if (Annotations.getVisible(method, Final.class) != null) {
                        flags |= Member.DECORATED_FINAL;
                    }
                    if (Annotations.getVisible(method, Mutable.class) != null) {
                        flags |= Member.DECORATED_MUTABLE;
                    }
                }
                methodAccess[index] = flags;
                methodNames[index] = ClassInfo.interner.apply(method.name);
                methodDescs[index] = ClassInfo.interner.apply(method.desc);
                index++;
            }
            return new Members(fieldAccess, fieldNames, fieldDescs, methodAccess, methodNames, methodDescs);
        }

        static Members fromClass(Class<?> cls) {
            java.lang.reflect.Field[] declaredFields = cls.getDeclaredFields();
            java.lang.reflect.Method[] declaredMethods = cls.getDeclaredMethods();
            Constructor<?>[] declaredConstructors = cls.getDeclaredConstructors();
            int fieldCount = 0;
            for (java.lang.reflect.Field field : declaredFields) {
                if ((field.getModifiers() & (Modifier.PROTECTED | Modifier.PUBLIC)) != 0) {
                    fieldCount++;
                }
            }
            int methodCount = 0;
            for (java.lang.reflect.Method method : declaredMethods) {
                if ((method.getModifiers() & (Modifier.PROTECTED | Modifier.PUBLIC)) != 0) {
                    methodCount++;
                }
            }
            for (Constructor<?> ctor : declaredConstructors) {
                if ((ctor.getModifiers() & (Modifier.PROTECTED | Modifier.PUBLIC)) != 0) {
                    methodCount++;
                }
            }
            if (fieldCount == 0 && methodCount == 0) {
                return Members.EMPTY;
            }
            int[] fieldAccess = fieldCount == 0 ? ClassInfo.EMPTY_INTS : new int[fieldCount];
            String[] fieldNames = fieldCount == 0 ? ClassInfo.EMPTY_STRINGS : new String[fieldCount];
            String[] fieldDescs = fieldCount == 0 ? ClassInfo.EMPTY_STRINGS : new String[fieldCount];
            int index = 0;
            for (java.lang.reflect.Field field : declaredFields) {
                if ((field.getModifiers() & (Modifier.PROTECTED | Modifier.PUBLIC)) == 0) {
                    continue;
                }
                fieldAccess[index] = field.getModifiers();
                fieldNames[index] = ClassInfo.interner.apply(field.getName());
                fieldDescs[index] = ClassInfo.interner.apply(org.objectweb.asm.Type.getDescriptor(field.getType()));
                index++;
            }
            int[] methodAccess = methodCount == 0 ? ClassInfo.EMPTY_INTS : new int[methodCount];
            String[] methodNames = methodCount == 0 ? ClassInfo.EMPTY_STRINGS : new String[methodCount];
            String[] methodDescs = methodCount == 0 ? ClassInfo.EMPTY_STRINGS : new String[methodCount];
            index = 0;
            String init = ClassInfo.interner.apply("<init>");
            for (Constructor<?> ctor : declaredConstructors) {
                if ((ctor.getModifiers() & (Modifier.PROTECTED | Modifier.PUBLIC)) == 0) {
                    continue;
                }
                methodAccess[index] = ctor.getModifiers();
                methodNames[index] = init;
                methodDescs[index] = ClassInfo.interner.apply(org.objectweb.asm.Type.getConstructorDescriptor(ctor));
                index++;
            }
            for (java.lang.reflect.Method method : declaredMethods) {
                if ((method.getModifiers() & (Modifier.PROTECTED | Modifier.PUBLIC)) == 0) {
                    continue;
                }
                methodAccess[index] = method.getModifiers();
                methodNames[index] = ClassInfo.interner.apply(method.getName());
                methodDescs[index] = ClassInfo.interner.apply(org.objectweb.asm.Type.getMethodDescriptor(method));
                index++;
            }
            return new Members(fieldAccess, fieldNames, fieldDescs, methodAccess, methodNames, methodDescs);
        }

    }

    /**
     * Initialise the ClassInfo for {@link Object}
     */
    private ClassInfo() {
        this.name = ClassInfo.JAVA_LANG_OBJECT;
        this.superName = null;
        this.outerName = null;
        this.flags = Opcodes.ACC_PUBLIC | ClassInfo.PROBABLY_STATIC;
        this.interfaces = ClassInfo.EMPTY_STRINGS;
        this.nest = null;
        this.signature = null;
        this.members = Members.forObject();
    }

    /**
     * Initialise a ClassInfo from service-supplied {@link ClassMetadata},
     * header only. Members are loaded on demand
     */
    private ClassInfo(ClassMetadata metadata) {
        boolean hasInnerEntry = metadata.getInnerAccess() >= 0;
        String outerFieldDesc = metadata.getOuterFieldDesc();
        boolean isProbablyStatic = outerFieldDesc == null;
        boolean isInner = hasInnerEntry || metadata.getEnclosingClass() != null || !isProbablyStatic;
        this.name = ClassInfo.interner.apply(metadata.getName());
        this.superName = ClassInfo.resolveSuperName(this.name, metadata.getSuperName(), metadata.getAccess());
        this.outerName = ClassInfo.internNullable(hasInnerEntry ? metadata.getInnerOuterName()
                : metadata.getEnclosingClass() != null ? metadata.getEnclosingClass() : ClassInfo.stripDescriptor(outerFieldDesc));
        this.flags = (hasInnerEntry ? metadata.getInnerAccess() : metadata.getAccess())
                | (isInner ? ClassInfo.INNER : 0)
                | (isProbablyStatic ? ClassInfo.PROBABLY_STATIC : 0)
                | ((metadata.getAccess() & Opcodes.ACC_INTERFACE) != 0 ? ClassInfo.INTERFACE : 0);
        this.interfaces = ClassInfo.internStrings(metadata.getInterfaces());
        this.nest = ClassInfo.createNest(metadata.getNestHost(), metadata.getNestMembers());
        this.signature = ClassInfo.internNullable(metadata.getSignature());
    }

    /**
     * Initialise a ClassInfo from the supplied {@link ClassNode}
     *
     * @param classNode Class node to inspect
     */
    private ClassInfo(ClassNode classNode) {
        Section timer = ClassInfo.profiler.begin(Profiler.ROOT, "class.meta");
        try {
            FieldNode outerField = ClassInfo.outerField(classNode);
            boolean isProbablyStatic = outerField == null;
            int access = classNode.access;
            boolean isInner = classNode.outerClass != null || !isProbablyStatic;
            String outerName = classNode.outerClass;
            InnerClassNode self = null;
            for (InnerClassNode innerClass : classNode.innerClasses) {
                if (classNode.name.equals(innerClass.name)) {
                    self = innerClass;
                }
            }
            if (self != null) {
                access = self.access;
                isInner = true;
                outerName = self.outerName;
            } else if (outerName == null && outerField != null) {
                outerName = ClassInfo.stripDescriptor(outerField.desc);
            }
            this.name = ClassInfo.interner.apply(classNode.name);
            this.superName = ClassInfo.resolveSuperName(this.name, classNode.superName, classNode.access);
            this.outerName = ClassInfo.internNullable(outerName);
            this.flags = access | (isInner ? ClassInfo.INNER : 0) | (isProbablyStatic ? ClassInfo.PROBABLY_STATIC : 0)
                    | ((classNode.access & Opcodes.ACC_INTERFACE) != 0 ? ClassInfo.INTERFACE : 0);
            this.interfaces = ClassInfo.internStrings(classNode.interfaces);
            boolean isMixin = classNode instanceof MixinClassNode;
            if (isMixin) {
                this.role(true).mixin = ((MixinClassNode)classNode).getMixin();
            }
            this.nest = ClassInfo.createNest(ClassNodeAdapter.getNestHostClass(classNode), ClassNodeAdapter.getNestMembers(classNode));
            this.signature = ClassInfo.internNullable(classNode.signature);
            this.members = Members.fromClassNode(classNode, isMixin);
        } finally {
            timer.end();
        }
    }

    /**
     * Initialise a ClassInfo from a {@link Class}, header only. Members are
     * reflected on demand
     */
    private ClassInfo(Class<?> cls) {
        boolean isInner = cls.getEnclosingClass() != null;
        boolean isProbablyStatic = !isInner || Modifier.isStatic(cls.getModifiers());
        this.name = ClassInfo.interner.apply(ClassInfo.getName(cls));
        this.superName = cls == Object.class ? null : (cls.getSuperclass() != null
                ? ClassInfo.interner.apply(ClassInfo.getName(cls.getSuperclass())) : ClassInfo.JAVA_LANG_OBJECT);
        this.outerName = ClassInfo.internNullable(cls.getDeclaringClass() != null ? ClassInfo.getName(cls.getDeclaringClass()) : null);
        this.flags = cls.getModifiers() | ClassInfo.FROM_REFLECTION | (isInner ? ClassInfo.INNER : 0)
                | (isProbablyStatic ? ClassInfo.PROBABLY_STATIC : 0) | (cls.isInterface() ? ClassInfo.INTERFACE : 0);
        Class<?>[] ifaces = cls.getInterfaces();
        this.interfaces = ifaces.length == 0 ? ClassInfo.EMPTY_STRINGS : new String[ifaces.length];
        for (int i = 0; i < ifaces.length; i++) {
            this.interfaces[i] = ClassInfo.interner.apply(ClassInfo.getName(ifaces[i]));
        }
        this.nest = null;
        this.signature = ClassInfo.UNKNOWN_SIGNATURE;
    }

    private static String getName(Class<?> cls) {
        return cls.getName().replace('.', '/');
    }

    private static String internNullable(String value) {
        return value != null ? ClassInfo.interner.apply(value) : null;
    }

    private static String[] internStrings(List<String> list) {
        if (list == null || list.isEmpty()) {
            return ClassInfo.EMPTY_STRINGS;
        }
        String[] strings = new String[list.size()];
        for (int i = 0; i < strings.length; i++) {
            strings[i] = ClassInfo.interner.apply(list.get(i));
        }
        return strings;
    }

    /**
     * Null only for java/lang/Object and module-info, so {@link #getSuperClass}
     * cannot recurse back into the same class
     */
    private static String resolveSuperName(String name, String superName, int access) {
        if (superName != null) {
            return ClassInfo.interner.apply(superName);
        }
        if (ClassInfo.JAVA_LANG_OBJECT.equals(name) || (access & Opcodes.ACC_MODULE) != 0) {
            return null;
        }
        return ClassInfo.JAVA_LANG_OBJECT;
    }

    private static String stripDescriptor(String desc) {
        if (desc == null) {
            return null;
        }
        return desc.startsWith("L") && desc.endsWith(";") ? desc.substring(1, desc.length() - 1) : desc;
    }

    /**
     * The first synthetic this$ field, which inner classes that reference
     * their outer class declare
     */
    private static FieldNode outerField(ClassNode classNode) {
        for (FieldNode field : classNode.fields) {
            if ((field.access & Opcodes.ACC_SYNTHETIC) != 0 && field.name.startsWith("this$")) {
                return field;
            }
        }
        return null;
    }

    private static boolean isInitialiser(String name) {
        return name.startsWith("<");
    }

    private static Nest createNest(String host, List<String> members) {
        if (host == null && (members == null || members.isEmpty())) {
            return null;
        }
        return new Nest(ClassInfo.internNullable(host), ClassInfo.internStrings(members));
    }

    private static List<FrameData> gatherFrames(MethodNode method) {
        int count = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof FrameNode) {
                count++;
            }
        }
        if (count == 0) {
            return ClassInfo.EMPTY_FRAMES;
        }
        List<FrameData> frames = new ArrayList<FrameData>(count);
        int firstNonArgLocal = Bytecode.getFirstNonArgLocalIndex(method);
        int index = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof FrameNode) {
                frames.add(new FrameData(index, (FrameNode)insn, firstNonArgLocal));
            }
            index++;
        }
        return frames;
    }

    /**
     * Mixin and target state, which most classes never need
     *
     * @param create whether to create the role when absent
     * @return null when create is false and the class has none yet
     */
    private Role role(boolean create) {
        Role role = this.role;
        if (role == null && create) {
            synchronized (this) {
                role = this.role;
                if (role == null) {
                    role = this.role = new Role();
                }
            }
        }
        return role;
    }

    private Members members() {
        Members members = this.members;
        return members != null ? members : this.loadMembers();
    }

    private synchronized Members loadMembers() {
        if (this.members == null) {
            this.members = this.readMembers();
        }
        return this.members;
    }

    private Members readMembers() {
        if ((this.flags & ClassInfo.FROM_REFLECTION) != 0) {
            try {
                return Members.fromClass(Class.forName(this.name.replace('/', '.'), false, ClassInfo.class.getClassLoader()));
            } catch (Exception ex) {
                ClassInfo.logger.catching(Level.TRACE, ex);
                ClassInfo.logger.warn("Error loading class: {} ({}: {})", this.name, ex.getClass().getName(), ex.getMessage());
                return Members.EMPTY;
            }
        }
        if (MixinService.getService() instanceof ICleanMixinService) {
            ClassMembers classMembers = ((ICleanMixinService)MixinService.getService()).getClassMembers(this.name);
            if (classMembers != null) {
                return Members.fromClassMembers(classMembers);
            }
        }
        ClassNode classNode = ClassInfo.readClassNode(this.name);
        return classNode != null ? Members.fromClassNode(classNode, false) : Members.EMPTY;
    }

    /**
     * Takes the signature and members from the node a transformation already
     * read, so they are not read again
     */
    synchronized void seedFromClassNode(ClassNode classNode) {
        if (this.signature == ClassInfo.UNKNOWN_SIGNATURE) {
            this.signature = ClassInfo.internNullable(classNode.signature);
        }
        if (this.members == null) {
            this.members = Members.fromClassNode(classNode, classNode instanceof MixinClassNode);
        }
    }

    private synchronized ClassSignature resolveSignature() {
        Object signature = this.signature;
        ClassSignature resolved;
        if (signature instanceof ClassSignature) {
            resolved = (ClassSignature)signature;
        } else if (signature instanceof String) {
            resolved = ClassSignature.of((String)signature);
        } else if (signature == ClassInfo.UNKNOWN_SIGNATURE) {
            ClassNode classNode = ClassInfo.readClassNode(this.name);
            resolved = classNode != null ? ClassSignature.of(classNode) : this.generateSignature();
        } else {
            resolved = this.generateSignature();
        }
        this.signature = resolved;
        return resolved;
    }

    private ClassSignature generateSignature() {
        ClassNode classNode = new ClassNode();
        classNode.superName = this.superName;
        classNode.interfaces = Arrays.<String>asList(this.interfaces);
        return ClassSignature.of(classNode);
    }

    /**
     * Frames for the declared method with the supplied original name and
     * descriptor, reading this class's bytecode at most once
     */
    private synchronized List<FrameData> readFrames(String originalName, String originalDesc) {
        List<FrameData>[] frames = this.loadFrames();
        Members members = this.members;
        for (int i = 0; i < members.methodNames.length; i++) {
            if (members.methodNames[i].equals(originalName) && members.methodDescs[i].equals(originalDesc)) {
                return frames[i];
            }
        }
        return ClassInfo.EMPTY_FRAMES;
    }

    @SuppressWarnings("unchecked")
    private List<FrameData>[] loadFrames() {
        Members members = this.members();
        if (members.methodFrames == null) {
            int count = members.methodNames.length;
            if (count == 0) {
                return ClassInfo.EMPTY_FRAME_LISTS;
            }
            List<FrameData>[] frames = (List<FrameData>[])new List<?>[count];
            Arrays.fill(frames, ClassInfo.EMPTY_FRAMES);
            ClassNode classNode = ClassInfo.readClassNode(this.name);
            if (classNode != null) {
                for (MethodNode method : classNode.methods) {
                    for (int i = 0; i < count; i++) {
                        if (members.methodNames[i].equals(method.name) && members.methodDescs[i].equals(method.desc)) {
                            frames[i] = ClassInfo.gatherFrames(method);
                            break;
                        }
                    }
                }
            }
            members.methodFrames = frames;
        }
        return members.methodFrames;
    }

    private Method method(int index) {
        Members members = this.members();
        if (members.methods == null) {
            members.methods = new Method[members.methodNames.length];
        }
        Method method = members.methods[index];
        if (method == null) {
            List<FrameData> frames;
            if (this == ClassInfo.OBJECT || (this.flags & ClassInfo.FROM_REFLECTION) != 0) {
                frames = null;
            } else if (members.methodFrames != null) {
                frames = members.methodFrames[index];
            } else {
                frames = ClassInfo.UNREAD_FRAMES;
            }
            method = new Method(members.methodAccess[index], members.methodNames[index], members.methodDescs[index], frames);
            members.methods[index] = method;
        }
        return method;
    }

    private Field field(int index) {
        Members members = this.members();
        if (members.fields == null) {
            members.fields = new Field[members.fieldNames.length];
        }
        Field field = members.fields[index];
        if (field == null) {
            field = new Field(members.fieldAccess[index], members.fieldNames[index], members.fieldDescs[index]);
            members.fields[index] = field;
        }
        return field;
    }

    /**
     * Whether a member with this original name and descriptor is declared or
     * was added, so that adding it again keeps the existing one
     */
    private boolean hasMember(Members members, String name, String desc, Type memberType) {
        String[] names = memberType == Type.METHOD ? members.methodNames : members.fieldNames;
        String[] descs = memberType == Type.METHOD ? members.methodDescs : members.fieldDescs;
        for (int i = 0; i < names.length; i++) {
            if (names[i].equals(name) && descs[i].equals(desc)) {
                return true;
            }
        }
        List<? extends Member> added = memberType == Type.METHOD ? members.addedMethods : members.addedFields;
        if (added != null) {
            for (Member member : added) {
                if (member.getOriginalName().equals(name) && member.getOriginalDesc().equals(desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@link Members#EMPTY} is shared, so swap it for a private instance
     * before anything gets added
     */
    private Members mutableMembers() {
        Members members = this.members();
        if (members == Members.EMPTY) {
            members = new Members(ClassInfo.EMPTY_INTS, ClassInfo.EMPTY_STRINGS, ClassInfo.EMPTY_STRINGS,
                    ClassInfo.EMPTY_INTS, ClassInfo.EMPTY_STRINGS, ClassInfo.EMPTY_STRINGS);
            this.members = members;
        }
        return members;
    }

    synchronized void addInterface(String iface) {
        String interned = ClassInfo.interner.apply(iface);
        String[] interfaces = this.interfaces;
        boolean found = false;
        for (String existing : interfaces) {
            if (existing.equals(interned)) {
                found = true;
                break;
            }
        }
        if (!found) {
            String[] updated = new String[interfaces.length + 1];
            System.arraycopy(interfaces, 0, updated, 0, interfaces.length);
            updated[interfaces.length] = interned;
            this.interfaces = updated;
        }
        this.getSignature().addInterface(interned);
    }

    synchronized void addMethod(MethodNode method) {
        Members members = this.mutableMembers();
        if (!this.hasMember(members, method.name, method.desc, Type.METHOD)) {
            if (members.addedMethods == null) {
                members.addedMethods = new ArrayList<Method>();
            }
            members.addedMethods.add(new Method(method, true));
        }
    }

    synchronized void addField(FieldNode field) {
        Members members = this.mutableMembers();
        if (!this.hasMember(members, field.name, field.desc, Type.FIELD)) {
            if (members.addedFields == null) {
                members.addedFields = new ArrayList<Field>();
            }
            members.addedFields.add(new Field(field, true));
        }
    }

    @SuppressWarnings("unchecked")
    private synchronized <M extends Member> M findMember(String name, String desc, int flags, Type memberType) {
        Members members = this.members();
        boolean isMethod = memberType == Type.METHOD;
        boolean skipInitialisers = !isMethod || (flags & ClassInfo.INCLUDE_INITIALISERS) == 0;
        int[] access = isMethod ? members.methodAccess : members.fieldAccess;
        String[] names = isMethod ? members.methodNames : members.fieldNames;
        String[] descs = isMethod ? members.methodDescs : members.fieldDescs;
        Member[] built = isMethod ? members.methods : members.fields;

        for (int i = 0; i < names.length; i++) {
            if (skipInitialisers && ClassInfo.isInitialiser(names[i])) {
                continue;
            }
            Member member = built != null ? built[i] : null;
            if (member != null) {
                if (member.equals(name, desc) && member.matchesFlags(flags)) {
                    return (M)member;
                }
            } else if (names[i].equals(name) && descs[i].equals(desc) && Member.matchesFlags(access[i], flags)) {
                return (M)(isMethod ? this.method(i) : this.field(i));
            }
        }

        List<? extends Member> added = isMethod ? members.addedMethods : members.addedFields;
        if (added != null) {
            for (Member member : added) {
                if (!(skipInitialisers && ClassInfo.isInitialiser(member.getOriginalName())) && member.equals(name, desc)
                        && member.matchesFlags(flags)) {
                    return (M)member;
                }
            }
        }

        return null;
    }

    /**
     * Add a mixin which targets this class
     */
    void addMixin(MixinInfo mixin) {
        if (this.isMixin()) {
            throw new IllegalArgumentException("Cannot add target " + this.getName() + " for " + mixin.getClassName() + " because the target is a mixin");
        }
        Role role = this.role();
        if (role.mixins == null) {
            role.mixins = new HashSet<MixinInfo>();
        }
        role.mixins.add(mixin);
    }
    
    /**
     * Add a mixin which has been applied to this class
     */
    void addAppliedMixin(MixinInfo mixin) {
        Role role = this.role();
        if (role.appliedMixins == null) {
            role.appliedMixins = new HashSet<MixinInfo>();
        }
        role.appliedMixins.add(mixin);
    }

    private Role role() {
        return this.role(true);
    }

    private MixinInfo mixin() {
        Role role = this.role(false);
        return role != null ? role.mixin : null;
    }

    private Set<MixinInfo> targetMixins() {
        Role role = this.role(false);
        return role != null && role.mixins != null ? role.mixins : Collections.<MixinInfo>emptySet();
    }

    /**
     * Get all mixins which target this class
     */
    public Set<IMixinInfo> getMixins() {
        if (this.isMixin()) {
            return Collections.<IMixinInfo>emptySet();
        }
        Role role = this.role(false);
        if (role != null && role.mixins != null) {
            return Collections.<IMixinInfo>unmodifiableSet(role.mixins);
        }

        return Collections.<IMixinInfo>unmodifiableSet(new AbstractSet<MixinInfo>() {
            @Override
            public Iterator<MixinInfo> iterator() {
                return ClassInfo.this.targetMixins().iterator();
            }

            @Override
            public int size() {
                return ClassInfo.this.targetMixins().size();
            }

            @Override
            public boolean contains(Object mixin) {
                return ClassInfo.this.targetMixins().contains(mixin);
            }
        });
    }

    /**
     * Get all mixins which have been successfully applied to this class
     */
    public Set<IMixinInfo> getAppliedMixins() {
        Role role = this.role(false);
        return role != null && role.appliedMixins != null
                ? Collections.<IMixinInfo>unmodifiableSet(role.appliedMixins) : Collections.<IMixinInfo>emptySet();
    }
    
    /**
     * Get whether this class is a mixin
     */
    public boolean isMixin() {
        return this.mixin() != null;
    }
    
    /**
     * Get the mixin this class declares, or null when it is not a mixin
     */
    public IMixinInfo getMixinInfo() {
        return this.mixin();
    }

    /**
     * Get whether this class is loadable mixin
     */
    public boolean isLoadable() {
        MixinInfo mixin = this.mixin();
        return mixin != null && mixin.isLoadable();
    }

    /**
     * Get whether this class has ACC_PUBLIC
     */
    public boolean isPublic() {
        return (this.flags & Opcodes.ACC_PUBLIC) != 0;
    }
    
    /**
     * Get whether this class is really public (only valid for inner classes
     * which may be "public" themselves but aren't actually visible because
     * their enclosing type is package-private for example.
     */
    public boolean isReallyPublic() {
        boolean isPublic = this.isPublic();
        if (!this.isInner() || !isPublic) {
            return isPublic;
        }
        
        ClassInfo outer = this;
        String outerName;
        while (outer != null && (outerName = outer.getOuterName()) != null) {
            outer = ClassInfo.forName(outerName);
            if (outer != null && !outer.isPublic()) {
                return false;
            }
        }
        
        return true;
    }
    
    /**
     * Get whether this class has ACC_PROTECTED (only valid for inner classes)
     */
    public boolean isProtected() {
        return (this.flags & Opcodes.ACC_PROTECTED) != 0;
    }
    
    /**
     * Get whether this class has ACC_PRIVATE (only valid for inner classes)
     */
    public boolean isPrivate() {
        return (this.flags & Opcodes.ACC_PRIVATE) != 0;
    }

    /**
     * Get whether this class has ACC_ABSTRACT
     */
    public boolean isAbstract() {
        return (this.flags & Opcodes.ACC_ABSTRACT) != 0;
    }

    /**
     * Get whether this class has ACC_SYNTHETIC
     */
    public boolean isSynthetic() {
        return (this.flags & Opcodes.ACC_SYNTHETIC) != 0;
    }

    /**
     * Get whether this class has ACC_FINAL
     */
    public boolean isFinal() {
        return (this.flags & Opcodes.ACC_FINAL) != 0;
    }

    /**
     * Get whether this class is probably static (or is not an inner class)
     */
    public boolean isProbablyStatic() {
        return (this.flags & ClassInfo.PROBABLY_STATIC) != 0;
    }

    /**
     * Get whether this class is an inner class
     */
    public boolean isInner() {
        return (this.flags & ClassInfo.INNER) != 0;
    }

    /**
     * Get whether this is an interface or not
     */
    public boolean isInterface() {
        return (this.flags & ClassInfo.INTERFACE) != 0;
    }

    /**
     * Get whether this is an enum or not
     */
    public boolean isEnum() {
        // Match Class#isEnum
        return (this.flags & Opcodes.ACC_ENUM) != 0 && "java/lang/Enum".equals(this.getSuperName());
    }

    /**
     * Returns the answer to life, the universe and everything
     */
    public Set<String> getInterfaces() {
        String[] interfaces = this.interfaces;
        return interfaces.length == 0 ? Collections.<String>emptySet()
                : interfaces.length == 1 ? Collections.singleton(interfaces[0])
                : ImmutableSet.<String>copyOf(interfaces);
    }

    @Override
    public String toString() {
        return this.getName();
    }
    
    MethodMapper getMethodMapper() {
        Role role = this.role();
        if (role.methodMapper == null) {
            role.methodMapper = new MethodMapper(MixinEnvironment.getCurrentEnvironment(), this);
        }
        return role.methodMapper;
    }

    public int getAccess() {
        return this.flags & ~ClassInfo.INTERNAL_FLAGS;
    }

    /**
     * Get the class name (binary name)
     */
    public String getName() {
        return this.name;
    }
    
    /**
     * Get the class name (java format)
     */
    public String getClassName() {
        return this.getName().replace('/', '.');
    }

    /**
     * Get the class name (simple name, java format)
     */
    public String getSimpleName() {
        String name = this.getName();
        int pos = name.lastIndexOf('/');
        return pos < 0 ? name : name.substring(pos + 1);
    }
    
    /**
     * Get the object type (ASM type)
     */
    public org.objectweb.asm.Type getType() {
        return org.objectweb.asm.Type.getObjectType(this.getName());
    }

    /**
     * Get the superclass name (binary name)
     */
    public String getSuperName() {
        return this.superName;
    }

    /**
     * Get the superclass info, can return null if the superclass cannot be
     * resolved
     */
    public ClassInfo getSuperClass() {
        this.refreshReferences();
        if (this.superClass == null && this.superName != null && !this.superName.equals(this.name)) {
            this.superClass = ClassInfo.forName(this.superName);
        }

        return this.superClass;
    }

    /**
     * Get the name of the outer class, or null if this is not an inner class
     */
    public String getOuterName() {
        return this.outerName;
    }

    /**
     * Get the outer class info, can return null if the outer class cannot be
     * resolved or if this is not an inner class
     */
    public ClassInfo getOuterClass() {
        String outerName = this.getOuterName();
        return outerName != null ? ClassInfo.forName(outerName) : null;
    }
    
    /**
     * Return the class signature
     * 
     * @return signature as a {@link ClassSignature} instance
     */
    public ClassSignature getSignature() {
        Object signature = this.signature;
        return signature instanceof ClassSignature ? (ClassSignature)signature : this.resolveSignature();
    }

    /**
     * Return the nest host declared in the class
     */
    public String getNestHost() {
        return this.nest != null && MixinEnvironment.getCompatibilityLevel().supports(LanguageFeatures.NESTING) ? this.nest.host : null;
    }

    /**
     * Get nest members declared in the class
     */
    public Set<String> getNestMembers() {
        if (this.nest == null || !MixinEnvironment.getCompatibilityLevel().supports(LanguageFeatures.NESTING)) {
            return Collections.<String>emptySet();
        }
        return this.nest.members.length == 0 ? Collections.<String>emptySet()
                : this.nest.members.length == 1 ? Collections.singleton(this.nest.members[0])
                : ImmutableSet.<String>copyOf(this.nest.members);
    }
    
    /**
     * Resolve the nest host for inner classes of this class. If the class
     * itself has a nest host, the host is returned so that members can be added
     * to it. If the class itself <em>is</em> a nest host (already has nest
     * members) or is neither a nest host or member (eg. per the specification
     * is already a nest host with itself as the sole member) then this method
     * simply returns this ClassInfo.
     */
    public ClassInfo resolveNestHost() {
        String nestHost = this.getNestHost();
        if (!Strings.isNullOrEmpty(nestHost)) {
            return ClassInfo.forName(nestHost);
        }
        return this;
    }
    
    /**
     * Class targets
     */
    List<ClassInfo> getTargets() {
        MixinInfo mixin = this.mixin();
        if (mixin != null) {
            List<ClassInfo> targets = new ArrayList<ClassInfo>();
            targets.add(this);
            targets.addAll(mixin.getTargets());
            return targets;
        }

        return ImmutableList.<ClassInfo>of(this);
    }

    /**
     * Get class/interface methods
     *
     * @return read-only view of class methods
     */
    public synchronized Set<Method> getMethods() {
        Members members = this.members();
        Set<Method> methods = new LinkedHashSet<Method>();
        for (int i = 0; i < members.methodNames.length; i++) {
            if (!ClassInfo.isInitialiser(members.methodNames[i])) {
                methods.add(this.method(i));
            }
        }
        if (members.addedMethods != null) {
            for (Method method : members.addedMethods) {
                if (!ClassInfo.isInitialiser(method.getOriginalName())) {
                    methods.add(method);
                }
            }
        }
        return Collections.<Method>unmodifiableSet(methods);
    }

    /**
     * If this is an interface, returns a set containing all methods in this
     * interface and all super interfaces. If this is a class, returns a set
     * containing all methods for all interfaces implemented by this class and
     * all super interfaces of those interfaces.
     *
     * @param  includeMixins Whether to include methods from mixins targeting
     *      this class info
     * @return read-only view of class methods
     */
    public Set<Method> getInterfaceMethods(boolean includeMixins) {
        Set<Method> methods = new HashSet<Method>();

        ClassInfo supClass = this.addMethodsRecursive(methods, includeMixins);
        if (!this.isInterface()) {
            while (supClass != null && supClass != ClassInfo.OBJECT) {
                supClass = supClass.addMethodsRecursive(methods, includeMixins);
            }
        }

        // Remove default methods.
        for (Iterator<Method> it = methods.iterator(); it.hasNext();) {
            if (!it.next().isAbstract()) {
                it.remove();
            }
        }

        return Collections.<Method>unmodifiableSet(methods);
    }

    /**
     * Recursive function used by {@link #getInterfaceMethods} to add all
     * interface methods to the supplied set
     *
     * @param methods Method set to add to
     * @param includeMixins Whether to include methods from mixins targeting
     *      this class info
     * @return superclass reference, used to make the code above more fluent
     */
    private ClassInfo addMethodsRecursive(Set<Method> methods, boolean includeMixins) {
        if (this.isInterface()) {
            for (Method method : this.getMethods()) {
                // Default methods take priority. They are removed later.
                if (!method.isAbstract()) {
                    // Remove the old method so the new one is added.
                    methods.remove(method);
                }
                methods.add(method);
            }
        } else if (!this.isMixin() && includeMixins) {
            for (MixinInfo mixin : this.targetMixins()) {
                mixin.getClassInfo().addMethodsRecursive(methods, includeMixins);
            }
        }

        for (String iface : this.interfaces) {
            ClassInfo.forName(iface).addMethodsRecursive(methods, includeMixins);
        }

        return this.getSuperClass();
    }

    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Superclass to search for in the hierarchy
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(Class<?> superClass) {
        return this.hasSuperClass(superClass, Traversal.NONE, superClass.isInterface());
    }

    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Superclass to search for in the hierarchy
     * @param traversal Traversal type to allow during this lookup
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(Class<?> superClass, Traversal traversal) {
        return this.hasSuperClass(superClass, traversal, superClass.isInterface());
    }
    
    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Superclass to search for in the hierarchy
     * @param traversal Traversal type to allow during this lookup
     * @param includeInterfaces True to include interfaces in the lookup
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(Class<?> superClass, Traversal traversal, boolean includeInterfaces) {
        String internalName = org.objectweb.asm.Type.getInternalName(superClass);
        if (ClassInfo.JAVA_LANG_OBJECT.equals(internalName)) {
            return true;
        }

        return this.findSuperClass(internalName, traversal, includeInterfaces) != null;
    }

    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Name of the superclass to search for in the hierarchy
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(String superClass) {
        return this.hasSuperClass(superClass, Traversal.NONE, false);
    }

    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Name of the superclass to search for in the hierarchy
     * @param traversal Traversal type to allow during this lookup
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(String superClass, Traversal traversal) {
        return this.hasSuperClass(superClass, traversal, false);
    }
    
    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Name of the superclass to search for in the hierarchy
     * @param traversal Traversal type to allow during this lookup
     * @param includeInterfaces True to include interfaces in the lookup
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(String superClass, Traversal traversal, boolean includeInterfaces) {
        if (ClassInfo.JAVA_LANG_OBJECT.equals(superClass)) {
            return true;
        }

        return this.findSuperClass(superClass, traversal, includeInterfaces) != null;
    }

    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Superclass to search for in the hierarchy
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(ClassInfo superClass) {
        return this.hasSuperClass(superClass, Traversal.NONE, false);
    }

    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Superclass to search for in the hierarchy
     * @param traversal Traversal type to allow during this lookup
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(ClassInfo superClass, Traversal traversal) {
        return this.hasSuperClass(superClass, traversal, false);
    }
    
    /**
     * Test whether this class has the specified superclass in its hierarchy
     *
     * @param superClass Superclass to search for in the hierarchy
     * @param traversal Traversal type to allow during this lookup
     * @param includeInterfaces True to include interfaces in the lookup
     * @return true if the specified class appears in the class's hierarchy
     *      anywhere
     */
    public boolean hasSuperClass(ClassInfo superClass, Traversal traversal, boolean includeInterfaces) {
        if (ClassInfo.OBJECT == superClass) {
            return true;
        }
        
        return this.findSuperClass(superClass.getName(), traversal, includeInterfaces) != null;
    }

    /**
     * Search for the specified superclass in this class's hierarchy. If found
     * returns the ClassInfo, otherwise returns null
     *
     * @param superClass Superclass name to search for
     * @return Matched superclass or null if not found
     */
    public ClassInfo findSuperClass(String superClass) {
        return this.findSuperClass(superClass, Traversal.NONE);
    }

    /**
     * Search for the specified superclass in this class's hierarchy. If found
     * returns the ClassInfo, otherwise returns null
     *
     * @param superClass Superclass name to search for
     * @param traversal Traversal type to allow during this lookup
     * @return Matched superclass or null if not found
     */
    public ClassInfo findSuperClass(String superClass, Traversal traversal) {
        return this.findSuperClass(superClass, traversal, false, new HashSet<String>());
    }
    
    /**
     * Search for the specified superclass in this class's hierarchy. If found
     * returns the ClassInfo, otherwise returns null
     *
     * @param superClass Superclass name to search for
     * @param traversal Traversal type to allow during this lookup
     * @param includeInterfaces True to include interfaces in the lookup
     * @return Matched superclass or null if not found
     */
    public ClassInfo findSuperClass(String superClass, Traversal traversal, boolean includeInterfaces) {
        if (ClassInfo.JAVA_LANG_OBJECT.equals(superClass)) {
            return null;
        }
        
        return this.findSuperClass(superClass, traversal, includeInterfaces, new HashSet<String>());
    }
    
    private ClassInfo findSuperClass(String superClass, Traversal traversal, boolean includeInterfaces, Set<String> traversed) {
        ClassInfo superClassInfo = this.getSuperClass();
        if (superClassInfo != null) {
            for (ClassInfo superTarget : superClassInfo.getTargets()) {
                if (superClass.equals(superTarget.getName())) {
                    return superClassInfo;
                }

                ClassInfo found = superTarget.findSuperClass(superClass, traversal.next(), includeInterfaces, traversed);
                if (found != null) {
                    return found;
                }
            }
        }
        
        if (includeInterfaces) {
            ClassInfo iface = this.findInterface(superClass);
            if (iface != null) {
                return iface;
            }
        }
        
        if (traversal.canTraverse()) {
            for (MixinInfo mixin : this.targetMixins()) {
                String mixinClassName = mixin.getClassName();
                if (traversed.contains(mixinClassName)) {
                    continue;
                }
                traversed.add(mixinClassName);
                ClassInfo mixinClass = mixin.getClassInfo();
                if (superClass.equals(mixinClass.getName())) {
                    return mixinClass;
                }
                ClassInfo targetSuper = mixinClass.findSuperClass(superClass, Traversal.ALL, includeInterfaces, traversed);
                if (targetSuper != null) {
                    return targetSuper;
                }
            }
        }

        return null;
    }

    private ClassInfo findInterface(String superClass) {
        for (String ifaceName : this.interfaces) {
            ClassInfo iface = ClassInfo.forName(ifaceName);
            if (superClass.equals(ifaceName)) {
                return iface;
            }
            ClassInfo superIface = iface.findInterface(superClass);
            if (superIface != null) {
                return superIface;
            }
        }
        return null;
    }

    /**
     * Walks up this class's hierarchy to find the first class targetted by the
     * specified mixin. This is used during mixin application to translate a
     * mixin reference to a "real class" reference <em>in the context of <b>this
     * </b> class</em>.
     *
     * @param mixin Mixin class to search for
     * @return corresponding (target) class for the specified mixin or null if
     *      no corresponding mixin was found
     */
    ClassInfo findCorrespondingType(ClassInfo mixin) {
        if (mixin == null || !mixin.isMixin() || this.isMixin()) {
            return null;
        }

        ClassInfo superClass = this;

        while (superClass != null && superClass != ClassInfo.OBJECT) {
            for (MixinInfo minion : superClass.targetMixins()) {
                if (minion.getClassInfo().equals(mixin)) {
                    return superClass;
                }
            }

            superClass = superClass.getSuperClass();
        }

        return null;
    }

    /**
     * Find out whether this (mixin) class has another mixin in its superclass
     * hierarchy. This method always returns false for non-mixin classes.
     *
     * @return true if and only if one or more mixins are found in the hierarchy
     *      of this mixin
     */
    public boolean hasMixinInHierarchy() {
        if (!this.isMixin()) {
            return false;
        }

        ClassInfo supClass = this.getSuperClass();

        while (supClass != null && supClass != ClassInfo.OBJECT) {
            if (supClass.isMixin()) {
                return true;
            }
            supClass = supClass.getSuperClass();
        }

        return false;
    }

    /**
     * Find out whether this (non-mixin) class has a mixin targetting
     * <em>any</em> of its superclasses. This method always returns false for
     * mixin classes.
     *
     * @return true if and only if one or more classes in this class's hierarchy
     *      are targetted by a mixin
     */
    public boolean hasMixinTargetInHierarchy() {
        if (this.isMixin()) {
            return false;
        }

        ClassInfo supClass = this.getSuperClass();

        while (supClass != null && supClass != ClassInfo.OBJECT) {
            if (!supClass.targetMixins().isEmpty()) {
                return true;
            }
            supClass = supClass.getSuperClass();
        }

        return false;
    }

    /**
     * Finds the specified private or protected method in this class's hierarchy
     *
     * @param method Method to search for
     * @param searchType Search strategy to use
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(MethodNode method, SearchType searchType) {
        return this.findMethodInHierarchy(method.name, method.desc, searchType, Traversal.NONE);
    }

    /**
     * Finds the specified private or protected method in this class's hierarchy
     *
     * @param method Method to search for
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(MethodNode method, SearchType searchType, Traversal traversal) {
        return this.findMethodInHierarchy(method.name, method.desc, searchType, traversal, 0);
    }

    /**
     * Finds the specified private or protected method in this class's hierarchy
     *
     * @param method Method to search for
     * @param searchType Search strategy to use
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(MethodNode method, SearchType searchType, int flags) {
        return this.findMethodInHierarchy(method.name, method.desc, searchType, Traversal.NONE, flags);
    }

    /**
     * Finds the specified private or protected method in this class's hierarchy
     *
     * @param method Method to search for
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(MethodNode method, SearchType searchType, Traversal traversal, int flags) {
        return this.findMethodInHierarchy(method.name, method.desc, searchType, traversal, flags);
    }

    /**
     * Finds the specified public or protected method in this class's hierarchy
     *
     * @param method Method to search for
     * @param searchType Search strategy to use
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(MethodInsnNode method, SearchType searchType) {
        return this.findMethodInHierarchy(method.name, method.desc, searchType, Traversal.NONE);
    }

    /**
     * Finds the specified public or protected method in this class's hierarchy
     *
     * @param method Method to search for
     * @param searchType Search strategy to use
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(MethodInsnNode method, SearchType searchType, int flags) {
        return this.findMethodInHierarchy(method.name, method.desc, searchType, Traversal.NONE, flags);
    }

    /**
     * Finds the specified public or protected method in this class's hierarchy
     *
     * @param name Method name to search for
     * @param desc Method descriptor
     * @param searchType Search strategy to use
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(String name, String desc, SearchType searchType, int flags) {
        return this.findMethodInHierarchy(name, desc, searchType, Traversal.NONE, flags);
    }

    /**
     * Finds the specified public or protected method in this class's hierarchy
     *
     * @param name Method name to search for
     * @param desc Method descriptor
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(String name, String desc, SearchType searchType, Traversal traversal) {
        return this.findMethodInHierarchy(name, desc, searchType, traversal, 0);
    }

    /**
     * Finds the specified public or protected method in this class's hierarchy
     *
     * @param name Method name to search for
     * @param desc Method descriptor
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethodInHierarchy(String name, String desc, SearchType searchType, Traversal traversal, int flags) {
        return this.findInHierarchy(name, desc, searchType, traversal, flags, Type.METHOD);
    }

    /**
     * Finds the specified private or protected field in this class's hierarchy
     *
     * @param field Field to search for
     * @param searchType Search strategy to use
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(FieldNode field, SearchType searchType) {
        return this.findFieldInHierarchy(field.name, field.desc, searchType, Traversal.NONE);
    }

    /**
     * Finds the specified private or protected field in this class's hierarchy
     *
     * @param field Field to search for
     * @param searchType Search strategy to use
     * @param flags search flags
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(FieldNode field, SearchType searchType, int flags) {
        return this.findFieldInHierarchy(field.name, field.desc, searchType, Traversal.NONE, flags);
    }

    /**
     * Finds the specified public or protected field in this class's hierarchy
     *
     * @param field Field to search for
     * @param searchType Search strategy to use
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(FieldInsnNode field, SearchType searchType) {
        return this.findFieldInHierarchy(field.name, field.desc, searchType, Traversal.NONE);
    }

    /**
     * Finds the specified public or protected field in this class's hierarchy
     *
     * @param field Field to search for
     * @param searchType Search strategy to use
     * @param flags search flags
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(FieldInsnNode field, SearchType searchType, int flags) {
        return this.findFieldInHierarchy(field.name, field.desc, searchType, Traversal.NONE, flags);
    }

    /**
     * Finds the specified public or protected field in this class's hierarchy
     *
     * @param name Field name to search for
     * @param desc Field descriptor
     * @param searchType Search strategy to use
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(String name, String desc, SearchType searchType) {
        return this.findFieldInHierarchy(name, desc, searchType, Traversal.NONE);
    }

    /**
     * Finds the specified public or protected field in this class's hierarchy
     *
     * @param name Field name to search for
     * @param desc Field descriptor
     * @param searchType Search strategy to use
     * @param flags search flags
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(String name, String desc, SearchType searchType, int flags) {
        return this.findFieldInHierarchy(name, desc, searchType, Traversal.NONE, flags);
    }

    /**
     * Finds the specified public or protected field in this class's hierarchy
     *
     * @param name Field name to search for
     * @param desc Field descriptor
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(String name, String desc, SearchType searchType, Traversal traversal) {
        return this.findFieldInHierarchy(name, desc, searchType, traversal, 0);
    }

    /**
     * Finds the specified public or protected field in this class's hierarchy
     *
     * @param name Field name to search for
     * @param desc Field descriptor
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @param flags search flags
     * @return the field object or null if the field could not be resolved
     */
    public Field findFieldInHierarchy(String name, String desc, SearchType searchType, Traversal traversal, int flags) {
        return this.findInHierarchy(name, desc, searchType, traversal, flags, Type.FIELD);
    }

    /**
     * Finds a public or protected member in the hierarchy of this class which
     * matches the supplied details
     *
     * @param name Member name to search
     * @param desc Member descriptor
     * @param searchType Search strategy to use
     * @param traversal Traversal type to allow during this lookup
     * @param flags Inclusion flags
     * @param type Type of member to search for (field or method)
     * @return the discovered member or null if the member could not be resolved
     */
    @SuppressWarnings("unchecked")
    private <M extends Member> M findInHierarchy(String name, String desc, SearchType searchType, Traversal traversal, int flags, Type type) {
        if (searchType == SearchType.ALL_CLASSES) {
            M member = this.findMember(name, desc, flags, type);
            if (member != null) {
                return member;
            }

            if (traversal.canTraverse()) {
                for (MixinInfo mixin : this.targetMixins()) {
                    M mixinMember = mixin.getClassInfo().findMember(name, desc, flags, type);
                    if (mixinMember != null) {
                        return this.cloneMember(mixinMember);
                    }
                }
            }
        }

        ClassInfo superClassInfo = this.getSuperClass();
        if (superClassInfo != null) {
            for (ClassInfo superTarget : superClassInfo.getTargets()) {
                M member = superTarget.findInHierarchy(name, desc, SearchType.ALL_CLASSES, traversal.next(), flags & ~ClassInfo.INCLUDE_PRIVATE,
                        type);
                if (member != null) {
                    return member;
                }
            }
        }
        
        if (type == Type.METHOD && (this.isInterface() || MixinEnvironment.getCompatibilityLevel().supports(LanguageFeatures.METHODS_IN_INTERFACES))) {
            for (String implemented : this.interfaces) {
                ClassInfo iface = ClassInfo.forName(implemented);
                if (iface == null) {
                    ClassInfo.logger.debug("Failed to resolve declared interface {} on {}", implemented, this.getName());
                    continue;
//                    throw new RuntimeException(new ClassNotFoundException(implemented));
                }
                M member = iface.findInHierarchy(name, desc, SearchType.ALL_CLASSES, traversal.next(), flags & ~ClassInfo.INCLUDE_PRIVATE, type);
                if (member != null) {
                    return  this.isInterface() ? member : (M)new InterfaceMethod(member);
                }
            }
        }

        return null;
    }

    /**
     * Effectively a clone method for member, placed here so that the enclosing
     * instance for the inner class is this class and not the enclosing instance
     * of the existing class. Basically creates a cloned member with this
     * ClassInfo as its parent.
     *
     * @param member member to clone
     * @return wrapper member
     */
    @SuppressWarnings("unchecked")
    private <M extends Member> M cloneMember(M member) {
        if (member instanceof Method) {
            return (M)new Method(member);
        }

        return (M)new Field(member);
    }

    /**
     * Finds the specified public or protected method in this class
     *
     * @param method Method to search for
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethod(MethodNode method) {
        return this.findMethod(method.name, method.desc, method.access);
    }

    /**
     * Finds the specified public or protected method in this class
     *
     * @param method Method to search for
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethod(MethodNode method, int flags) {
        return this.findMethod(method.name, method.desc, flags);
    }

    /**
     * Finds the specified public or protected method in this class
     *
     * @param method Method to search for
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethod(MethodInsnNode method) {
        return this.findMethod(method.name, method.desc, 0);
    }

    /**
     * Finds the specified public or protected method in this class
     *
     * @param method Method to search for
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethod(MethodInsnNode method, int flags) {
        return this.findMethod(method.name, method.desc, flags);
    }

    /**
     * Finds the specified public or protected method in this class
     *
     * @param name Method name to search for
     * @param desc Method signature to search for
     * @param flags search flags
     * @return the method object or null if the method could not be resolved
     */
    public Method findMethod(String name, String desc, int flags) {
        return this.findMember(name, desc, flags, Type.METHOD);
    }

    /**
     * Finds the specified field in this class
     *
     * @param field Field to search for
     * @return the field object or null if the field could not be resolved
     */
    public Field findField(FieldNode field) {
        return this.findField(field.name, field.desc, field.access);
    }

    /**
     * Finds the specified public or protected method in this class
     *
     * @param field Field to search for
     * @param flags search flags
     * @return the field object or null if the field could not be resolved
     */
    public Field findField(FieldInsnNode field, int flags) {
        return this.findField(field.name, field.desc, flags);
    }

    /**
     * Finds the specified field in this class
     *
     * @param name Field name to search for
     * @param desc Field signature to search for
     * @param flags search flags
     * @return the field object or null if the field could not be resolved
     */
    public Field findField(String name, String desc, int flags) {
        return this.findMember(name, desc, flags, Type.FIELD);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#equals(java.lang.Object)
     */
    @Override
    public boolean equals(Object other) {
        if (!(other instanceof ClassInfo)) {
            return false;
        }
        return ((ClassInfo)other).getName().equals(this.getName());
    }

    /* (non-Javadoc)
     * @see java.lang.Object#hashCode()
     */
    @Override
    public int hashCode() {
        return this.getName().hashCode();
    }

    /**
     * Return a ClassInfo for the supplied {@link ClassNode}. If a ClassInfo for
     * the class was already defined, then the original ClassInfo is returned
     * from the internal cache. Otherwise a new ClassInfo is created and
     * returned.
     *
     * @param classNode classNode to get info for
     * @return ClassInfo instance for the supplied classNode
     */
    static ClassInfo fromClassNode(ClassNode classNode) {
        ClassInfo info = ClassInfo.cache.get(classNode.name);
        if (info == null) {
            info = new ClassInfo(classNode);
            ClassInfo.cache.put(info.getName(), info);
        } else if (classNode instanceof MixinClassNode && !info.isMixin() && info.targetMixins().isEmpty()) {
            // Mixin editors can change the validation node after the placeholder was cached
            ClassInfo.logger.debug("Replacing placeholder class metadata for mixin {}", classNode.name);
            info = new ClassInfo(classNode);
            ClassInfo.cache.put(info.getName(), info);
            ClassInfo.mixinUpgrades.incrementAndGet();
        } else {
            info.seedFromClassNode(classNode);
        }
        return info;
    }

    private void refreshReferences() {
        int generation = ClassInfo.getMixinUpgrades();
        if (this.referencesGeneration != generation) {
            this.superClass = null;
            this.referencesGeneration = generation;
        }
    }

    /**
     * Get the number of times a placeholder ClassInfo has been replaced by the
     * metadata for the mixin it turned out to describe.
     *
     * <p>Consumers which cache decisions derived from {@link #isMixin}
     * can use this to detect that said decisions may need to be made again.
     *
     * @return placeholder replacement count
     */
    static int getMixinUpgrades() {
        return ClassInfo.mixinUpgrades.get();
    }

    /**
     * Return a ClassInfo for the specified class name, fetches the ClassInfo
     * from the cache where possible.
     *
     * @param className Binary name of the class to look up
     * @return ClassInfo for the specified class name or null if the specified
     *      name cannot be resolved for some reason
     */
    public static ClassInfo forName(String className) {
        className = className.replace('.', '/');

        ClassInfo info = ClassInfo.cache.get(className);
        if (!ClassInfo.cache.containsKey(className)) {
            try {
                // This would ideally check the platform classloader for other jdk classes, but needs extra api to do so
                if (className.startsWith("java/")) {
                    info = new ClassInfo(Class.forName(className.replace('/', '.'), false, ClassInfo.class.getClassLoader()));
                } else {
                    ClassMetadata metadata = MixinService.getService() instanceof ICleanMixinService
                            ? ((ICleanMixinService) MixinService.getService()).getClassMetadata(className)
                            : null;
                    if (metadata != null) {
                        info = new ClassInfo(metadata);
                    } else {
                        ClassNode classNode = MixinService.getService().getBytecodeProvider().getClassNode(className, true, ClassInfo.readerFlags());
                        info = new ClassInfo(classNode);
                    }
                }
            } catch (Exception ex) {
                ClassInfo.logger.catching(Level.TRACE, ex);
                ClassInfo.logger.warn("Error loading class: {} ({}: {})", className, ex.getClass().getName(), ex.getMessage());
//                ex.printStackTrace();
            }

            // Put null in the cache if load failed
            // Share the key with info.name, but only when they match so lookups by className still hit
            ClassInfo.cache.put(info != null && info.getName().equals(className) ? info.getName() : className, info);
            ClassInfo.logger.trace("Added class metadata for {} to metadata cache", className);
        }

        return info;
    }
    
    private static int readerFlags() {
        return MixinEnvironment.getCurrentEnvironment().getOption(Option.CLASSREADER_EXPAND_FRAMES) ? ClassReader.EXPAND_FRAMES : 0;
    }

    /**
     * Reads a class as {@link #forName} would, for the parts loaded lazily
     * (members, signatures, frames)
     *
     * @return null when the class can't be read
     */
    private static ClassNode readClassNode(String className) {
        try {
            return MixinService.getService().getBytecodeProvider().getClassNode(className, true, ClassInfo.readerFlags());
        } catch (Exception ex) {
            ClassInfo.logger.catching(Level.TRACE, ex);
            ClassInfo.logger.warn("Error loading class: {} ({}: {})", className, ex.getClass().getName(), ex.getMessage());
            return null;
        }
    }

    /**
     * Return a ClassInfo for the specified type descriptor, fetches the
     * ClassInfo from the cache where possible.
     *
     * @param descriptor Internal descriptor of the type to inspect
     * @param lookup Lookup type to use (literal/element)
     * @return ClassInfo for the specified class name or null if the specified
     *      name cannot be resolved for some reason
     */
    public static ClassInfo forDescriptor(String descriptor, TypeLookup lookup) {
        org.objectweb.asm.Type type; 
        try {
            type = org.objectweb.asm.Type.getObjectType(descriptor);
        } catch (IllegalArgumentException ex) {
            ClassInfo.logger.warn("Error resolving type from descriptor: {}", descriptor);
            return null;
        }
        return ClassInfo.forType(type, lookup);
    }
    
    /**
     * Return a ClassInfo for the specified class type, fetches the ClassInfo
     * from the cache where possible and generates the class meta if not.
     *
     * @param type Type to look up
     * @param lookup Lookup type to use (literal/element)
     * @return ClassInfo for the supplied type or null if the supplied type
     *      cannot be found or is a primitive type
     */
    public static ClassInfo forType(org.objectweb.asm.Type type, TypeLookup lookup) {
        if (type.getSort() == org.objectweb.asm.Type.ARRAY) {
            if (lookup == TypeLookup.ELEMENT_TYPE) {
                return ClassInfo.forType(type.getElementType(), TypeLookup.ELEMENT_TYPE);
            }
            return ClassInfo.OBJECT;
        } else if (type.getSort() < org.objectweb.asm.Type.ARRAY) {
            return null;
        }
        return ClassInfo.forName(type.getClassName().replace('.', '/'));
    }

    /**
     * Return a ClassInfo for the specified class name, but only if the class
     * information already exists in the cache. This prevents class loads in the
     * instance that a ClassInfo is only being retrieved for a class which
     * should definitely have already been processed but will be missing in case
     * of an error condition.
     *
     * @param className Binary name of the class to look up
     * @return ClassInfo for the specified class name or null if the specified
     *      class does not have an entry in the cache
     */
    public static ClassInfo fromCache(String className) {
        return ClassInfo.cache.get(className.replace('.', '/'));
    }

    /**
     * Return a ClassInfo for the specified class type, but only if the class
     * information already exists in the cache. This prevents class loads in the
     * instance that a ClassInfo is only being retrieved for a class which
     * should definitely have already been processed but will be missing in case
     * of an error condition.
     *
     * @param type Type to look up
     * @param lookup Lookup type to use (literal/element)
     * @return ClassInfo for the supplied type or null if the supplied type
     *      does not have an entry in the cache
     */
    public static ClassInfo fromCache(org.objectweb.asm.Type type, TypeLookup lookup) {
        if (type.getSort() == org.objectweb.asm.Type.ARRAY) {
            if (lookup == TypeLookup.ELEMENT_TYPE) {
                return ClassInfo.fromCache(type.getElementType(), TypeLookup.ELEMENT_TYPE);
            }
            return ClassInfo.OBJECT;
        } else if (type.getSort() < org.objectweb.asm.Type.ARRAY) {
            return null;
        }
        return ClassInfo.fromCache(type.getClassName());
    }

    /**
     * ASM logic applied via ClassInfo, returns first common superclass of
     * classes specified by <tt>type1</tt> and <tt>type2</tt>.
     * 
     * @param type1 First type
     * @param type2 Second type
     * @return common superclass info
     */
    public static ClassInfo getCommonSuperClass(String type1, String type2) {
        if (type1 == null || type2 == null) {
            return ClassInfo.OBJECT;
        }
        return ClassInfo.getCommonSuperClass(ClassInfo.forName(type1), ClassInfo.forName(type2));
    }
    
    /**
     * ASM logic applied via ClassInfo, returns first common superclass of
     * classes specified by <tt>type1</tt> and <tt>type2</tt>.
     * 
     * @param type1 First type
     * @param type2 Second type
     * @return common superclass info
     */
    public static ClassInfo getCommonSuperClass(org.objectweb.asm.Type type1, org.objectweb.asm.Type type2) {
        if (type1 == null || type2 == null
                || type1.getSort() != org.objectweb.asm.Type.OBJECT || type2.getSort() != org.objectweb.asm.Type.OBJECT) {
            return ClassInfo.OBJECT;
        }
        return ClassInfo.getCommonSuperClass(ClassInfo.forType(type1, TypeLookup.DECLARED_TYPE), ClassInfo.forType(type2, TypeLookup.DECLARED_TYPE));
    }

    /**
     * ASM logic applied via ClassInfo, returns first common superclass of
     * classes specified by <tt>type1</tt> and <tt>type2</tt>.
     * 
     * @param type1 First type
     * @param type2 Second type
     * @return common superclass info
     */
    private static ClassInfo getCommonSuperClass(ClassInfo type1, ClassInfo type2) {
        if (type1 == null || type2 == null) {
            return ClassInfo.OBJECT;
        }
        return ClassInfo.getCommonSuperClass(type1, type2, false);
    }

    /**
     * ASM logic applied via ClassInfo, returns first common superclass of
     * classes specified by <tt>type1</tt> and <tt>type2</tt>.
     * 
     * @param type1 First type
     * @param type2 Second type
     * @return common superclass info
     */
    public static ClassInfo getCommonSuperClassOrInterface(String type1, String type2) {
        if (type1 == null || type2 == null) {
            return ClassInfo.OBJECT;
        }
        return ClassInfo.getCommonSuperClassOrInterface(ClassInfo.forName(type1), ClassInfo.forName(type2));
    }
    
    /**
     * ASM logic applied via ClassInfo, returns first common superclass of
     * classes specified by <tt>type1</tt> and <tt>type2</tt>.
     * 
     * @param type1 First type
     * @param type2 Second type
     * @return common superclass info
     */
    public static ClassInfo getCommonSuperClassOrInterface(org.objectweb.asm.Type type1, org.objectweb.asm.Type type2) {
        if (type1 == null || type2 == null
                || type1.getSort() != org.objectweb.asm.Type.OBJECT || type2.getSort() != org.objectweb.asm.Type.OBJECT) {
            return ClassInfo.OBJECT;
        }
        return ClassInfo.getCommonSuperClassOrInterface(ClassInfo.forType(type1, TypeLookup.DECLARED_TYPE),
                ClassInfo.forType(type2, TypeLookup.DECLARED_TYPE));
    }

    /**
     * ASM logic applied via ClassInfo, returns first common superclass or
     * interface of classes specified by <tt>type1</tt> and <tt>type2</tt>.
     * 
     * @param type1 First type
     * @param type2 Second type
     * @return common superclass info
     */
    public static ClassInfo getCommonSuperClassOrInterface(ClassInfo type1, ClassInfo type2) {
        return ClassInfo.getCommonSuperClass(type1, type2, true);
    }

    private static ClassInfo getCommonSuperClass(ClassInfo type1, ClassInfo type2, boolean includeInterfaces) {
        if (type1.hasSuperClass(type2, Traversal.NONE, includeInterfaces)) {
            return type2;
        } else if (type2.hasSuperClass(type1, Traversal.NONE, includeInterfaces)) {
            return type1;
        } else if (type1.isInterface() || type2.isInterface()) {
            return ClassInfo.OBJECT;
        }
        
        do {
            type1 = type1.getSuperClass();
            if (type1 == null) {
                return ClassInfo.OBJECT;
            }
        } while (!type2.hasSuperClass(type1, Traversal.NONE, includeInterfaces));
        
        return type1;
    }

    public static boolean isMixin(String className) {
        ClassInfo cachedInfo = ClassInfo.fromCache(className);
        if (cachedInfo == null) {
            // Mixin infos are forcefully cached, so this isn't one
            return false;
        }
        return cachedInfo.isMixin();
    }

}
