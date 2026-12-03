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

import com.google.common.primitives.Chars;
import org.spongepowered.asm.logging.ILogger;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.CleanroomUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.injection.struct.InjectionInfo;
import org.spongepowered.asm.mixin.transformer.ClassInfo.Method;
import org.spongepowered.asm.mixin.transformer.MixinInfo.MixinMethodNode;
import org.spongepowered.asm.service.MixinService;

import com.google.common.base.Strings;
import org.spongepowered.asm.util.asm.MethodNodeEx;

/**
 * Maintains method remaps for a target class
 */
class MethodMapper {

    /**
     * Logger
     */
    private static final ILogger logger = MixinService.getService().getLogger("CleanMix");
    
    private final ClassInfo info;

    public MethodMapper(MixinEnvironment env, ClassInfo info) {
        this.info = info;
    }
    
    public ClassInfo getClassInfo() {
        return this.info;
    }

    /**
     * Conforms an injector handler method
     * 
     * @param mixin owner mixin
     * @param handler annotated injector handler method
     * @param method method in target
     */
    public void remapHandlerMethod(MixinInfo mixin, MethodNode handler, Method method) {
        if (!(handler instanceof MixinMethodNode) || !((MixinMethodNode)handler).isInjector()) {
            return;
        }
        
        if (method.isUnique()) {
            MethodMapper.logger.warn("Redundant @Unique on injector method {} in {}. Injectors are implicitly unique", method, mixin);
        }
        
        if (method.isRenamed()) {
            handler.name = method.getName();
            return;
        }
        
        String handlerName = this.getHandlerName(mixin, (MixinMethodNode)handler);
        handler.name = method.conform(handlerName);
        if (mixin.hasMultipleTargets()) {
            method.setHandlerMixin(mixin);
        }
    }
    
    /**
     * Get the name for a handler method provided a source mixin method
     * 
     * @param method mixin method
     * @return conformed handler name
     */
    public String getHandlerName(MixinInfo mixin, MixinMethodNode method) {
        String prefix = InjectionInfo.getInjectorPrefix(method.getInjectorAnnotation());
        String classUID = mixin.getHandlerClassUID();
        String mod = MethodMapper.getMixinSourceId(mixin, "");
        String methodName = method.name;
        if (!mod.isEmpty()) {
            //It's common for mods to prefix their own handlers, let's account for that happening
            if (methodName.startsWith(mod) && methodName.length() > mod.length() + 1 && Chars.contains(new char[] {'_', '$'}, methodName.charAt(mod.length()))) {
                String shortName = methodName.substring(mod.length() + 1);
                char alternateSeparator = methodName.charAt(mod.length()) == '_' ? '$' : '_';
                String alternateName = mod + alternateSeparator + shortName;
                if (mixin.getClassInfo().getMethods().stream().map(Method::getOriginalName)
                        .noneMatch(name -> name.equals(shortName) || name.equals(alternateName))) {
                    methodName = shortName;
                }
            }
            mod += '$';
        }
        return String.format("%s$%s000$%s%s", prefix, classUID, mod, methodName);
    }

    /**
     * Get a unique name for a method
     * 
     * @param method Method to obtain a unique name for
     * @param sessionId Session ID, for uniqueness
     * @param preservePrefix If true, appends the unique part, preserving any
     *      method name prefix
     * @return Unique method name
     */
    public String getUniqueName(MixinInfo mixin, MethodNode method, String sessionId, boolean preservePrefix) {
        String uniqueId = mixin.getUniqueClassUID();
        String methodName = method.name;
        if (method instanceof MethodNodeEx) {
            String mod = MethodMapper.getMixinSourceId(mixin, "");
            if (!mod.isEmpty()) {
                //It's rarer for mods to prefix their @Unique methods, but let's account for it anyway
                if (methodName.startsWith(mod) && methodName.length() > mod.length() + 1 && Chars.contains(new char[] {'_', '$'}, methodName.charAt(mod.length()))) {
                    uniqueId += methodName.charAt(mod.length()) == '_' ? 'u' : 's';
                    methodName = methodName.substring(mod.length() + 1);
                }
                if (preservePrefix) {
                    methodName += '$' + mod;
                } else {
                    methodName = mod + '$' + methodName;
                }
            }
        }
        String pattern = preservePrefix ? "%2$s_$md$%1$s$%3$s" : "md%s$%s$%s";
        return String.format(pattern, sessionId.substring(sessionId.length() - 6), methodName, uniqueId);
    }

    /**
     * Get a unique name for a field
     * 
     * @param field Field to obtain a unique name for
     * @param sessionId Session ID, for uniqueness
     * @return Unique field name
     */
    public String getUniqueName(MixinInfo mixin, FieldNode field, String sessionId) {
        return String.format("fd%s$%s%s$%s", sessionId.substring(sessionId.length() - 6), MethodMapper.getMixinSourceId(mixin, "$"), field.name,
                mixin.getUniqueClassUID());
    }

    /**
     * Get clean sourceId from mixin
     *
     * @param mixin mixin info
     * @return clean source id with dollar suffix or empty string
     */
    private static String getMixinSourceId(MixinInfo mixin, String separator) {
        String sourceId = mixin.getConfig().getCleanSourceId();
        if (sourceId == null) {
            String modId = CleanroomUtil.getModId(mixin.getConfig(), null);
            if (modId == null) {
                return "";
            }
            return modId + separator;
        }
        if (sourceId.length() > 12) {
            sourceId = sourceId.substring(0, 12);
        }
        return String.format("%s%s", sourceId, separator);
    }

    /**
     * Resolve a conformed handler name for one target of a multi-target mixin,
     * by writing the target's index over the zeroes which follow the class UID
     * 
     * @param mixin mixin which declares the handler
     * @param conformedName name shared by all targets
     * @param target target being applied to
     * @param superCall true to resolve against the target's superclass
     * @return handler name in the target
     */
    static String getTargetHandlerName(MixinInfo mixin, String conformedName, ClassInfo target, boolean superCall) {
        if (superCall && target != null) {
            target = target.getSuperClass();
        }
        int index = mixin.getHandlerTargetIndex(target);
        if (index == 0) {
            return conformedName;
        }
        String classUID = mixin.getHandlerClassUID();
        int start = conformedName.indexOf(classUID) + classUID.length();
        return conformedName.substring(0, start) + Strings.padStart(Integer.toHexString(index), 3, '0') + conformedName.substring(start + 3);
    }

    /**
     * Get a unique identifier for a class
     * 
     * @param hash Hash of the class name
     * @param collisionIndex Number of earlier classes with the same hash
     * @return unique identifier
     */
    static String getClassUID(int hash, int collisionIndex) {
        String uid = MethodMapper.encodeClassUID(hash);
        return collisionIndex == 0 ? uid : uid + 'z' + MethodMapper.encodeClassUID(collisionIndex);
    }

    /**
     * Encode a value as eight letters
     * 
     * @param value value to encode
     * @return encoded string
     */
    private static String encodeClassUID(int value) {
        char[] uid = new char[8];
        for (int index = uid.length - 1; index >= 0; index--) {
            uid[index] = (char)('a' + (value & 0xf));
            value >>>= 4;
        }
        return new String(uid);
    }

}
