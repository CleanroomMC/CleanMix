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
package org.spongepowered.asm.service.clean;

import java.util.List;

/**
 * A class's header as the service already knows it, after the transformers
 * that run before Mixin. A class the service has already defined may also
 * carry Mixin's changes. That is safe because ClassInfo caches every class
 * Mixin transforms before it is defined, and never asks for it again.
 *
 * <p>The header answers hierarchy queries on its own. Declared members are
 * requested separately through
 * {@link ICleanMixinService#getClassMembers(String)} the first time ClassInfo
 * needs them.</p>
 */
public final class ClassMetadata {

    private final String name;

    private final int access;

    private final String superName;

    private final List<String> interfaces;

    private final String signature;

    private final String enclosingClass;

    private final int innerAccess;

    private final String innerOuterName;

    private final String outerFieldDesc;

    private final String nestHost;

    private final List<String> nestMembers;

    /**
     * @param name binary name of the class, with slashes
     * @param access the class declaration's access flags
     * @param superName null for java/lang/Object and module-info
     * @param interfaces empty when the class declares none
     * @param signature the generic Signature attribute, or null when the
     *      class declares none
     * @param enclosingClass the EnclosingMethod attribute's class, or null
     * @param innerAccess the access the class's own InnerClasses entry
     *      declares, or -1 when it has none. When several entries match the
     *      class the last matching entry is used
     * @param innerOuterName that entry's outer class, null for local and
     *      anonymous classes
     * @param outerFieldDesc descriptor of the first synthetic this$ field, or
     *      null when the class declares none
     * @param nestHost the NestHost attribute, or null
     * @param nestMembers empty when the class declares none
     */
    public ClassMetadata(String name, int access, String superName, List<String> interfaces, String signature,
            String enclosingClass, int innerAccess, String innerOuterName, String outerFieldDesc, String nestHost,
            List<String> nestMembers) {
        this.name = name;
        this.access = access;
        this.superName = superName;
        this.interfaces = interfaces;
        this.signature = signature;
        this.enclosingClass = enclosingClass;
        this.innerAccess = innerAccess;
        this.innerOuterName = innerOuterName;
        this.outerFieldDesc = outerFieldDesc;
        this.nestHost = nestHost;
        this.nestMembers = nestMembers;
    }

    /**
     * @return binary name of the class, with slashes
     */
    public String getName() {
        return this.name;
    }

    /**
     * @return the class declaration's access flags
     */
    public int getAccess() {
        return this.access;
    }

    /**
     * @return the superclass's binary name, or null for java/lang/Object and
     *      module-info
     */
    public String getSuperName() {
        return this.superName;
    }

    /**
     * @return the declared interfaces, empty when none
     */
    public List<String> getInterfaces() {
        return this.interfaces;
    }

    /**
     * @return the generic Signature attribute, or null
     */
    public String getSignature() {
        return this.signature;
    }

    /**
     * @return the EnclosingMethod attribute's class, or null
     */
    public String getEnclosingClass() {
        return this.enclosingClass;
    }

    /**
     * @return the access the class's own InnerClasses entry declares, or -1
     *      when it has none
     */
    public int getInnerAccess() {
        return this.innerAccess;
    }

    /**
     * @return that entry's outer class, or null for local and anonymous
     *      classes
     */
    public String getInnerOuterName() {
        return this.innerOuterName;
    }

    /**
     * @return descriptor of the first synthetic this$ field, or null
     */
    public String getOuterFieldDesc() {
        return this.outerFieldDesc;
    }

    /**
     * @return the NestHost attribute, or null
     */
    public String getNestHost() {
        return this.nestHost;
    }

    /**
     * @return the declared nest members, empty when none
     */
    public List<String> getNestMembers() {
        return this.nestMembers;
    }

}
