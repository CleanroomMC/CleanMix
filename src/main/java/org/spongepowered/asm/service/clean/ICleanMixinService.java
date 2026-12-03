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

import org.spongepowered.asm.mixin.MixinEnvironment;

import java.net.URI;
import java.net.URL;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * CleanMix extension methods for IMixinService instances
 */
public interface ICleanMixinService {

    /**
     * Get a resource from the appropriate classloader, this is
     * delegated via the service so that the service can choose the correct
     * classloader from which to obtain the resource.
     *
     * @param name resource path
     * @return resource or null if resource not found
     */
    URL getResource(String name);

    /**
     * Resolve a suitable string source identifier for the
     * {@link org.spongepowered.asm.launch.platform.container.ContainerHandleURI} to take in
     *
     * @param source uri path of source
     * @return suitable string source identifier or null if it cannot be resolved
     */
    String getSourceId(URI source);

    /**
     * Pass a phase transitioner based on {@link MixinEnvironment#gotoPhase(MixinEnvironment.Phase)}
     * to allow clean services to be able to transition phases from within the service class.
     *
     * @param transitioner method that consumes phases to transition environments
     */
    void acceptPhaseTransitioner(Consumer<MixinEnvironment.Phase> transitioner);

    /**
     * @return the mixin session ID, ending in six hexadecimal digits, or null to use a random UUID
     */
    default String getMixinSessionId() {
        return null;
    }

    /**
     * Transforms a class the hot swap agent redefines through the platform's own steps, including those around Mixin.
     *
     * @param name a binary name
     * @param bytes the class as the debugger supplies it, or null to read it again from its source because its mixins
     *      changed
     * @return the bytes to define, or null to have the agent apply mixins alone
     */
    default byte[] redefineClass(String name, byte[] bytes) {
        return null;
    }

    /**
     * Get the interner CleanMix passes long-lived, heavily duplicated strings
     * from the specified source through. Called once per source, the result
     * is kept and must be thread-safe. The default does not intern.
     *
     * @param source part of CleanMix the strings come from
     * @return function returning a pooled instance equal to its argument
     */
    default UnaryOperator<String> getStringInterner(InternSource source) {
        return UnaryOperator.identity();
    }

    /**
     * Get the header of a class after the transformers that run before Mixin,
     * so ClassInfo can skip reading it as bytecode. Called once per class
     * ClassInfo looks up by name. The header carries no declared members,
     * those are requested through {@link #getClassMembers(String)} on demand.
     * See {@link ClassMetadata} for classes Mixin has already changed.
     *
     * @param name binary name of the class, with slashes
     * @return the header, or null when the service doesn't know it and the
     *      class should be read as bytecode
     */
    default ClassMetadata getClassMetadata(String name) {
        return null;
    }

    /**
     * Get the declared fields and methods of a class whose header came from
     * {@link #getClassMetadata(String)}. Called on demand the first time
     * ClassInfo needs declared members for that class, so services only pay
     * for member lists on classes whose members are actually queried.
     *
     * @param name binary name of the class, with slashes
     * @return the declared members, or null when the service doesn't know
     *      them and the class should be read as bytecode
     */
    default ClassMembers getClassMembers(String name) {
        return null;
    }

}
