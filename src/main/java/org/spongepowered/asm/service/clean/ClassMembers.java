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

/**
 * A class's declared fields and methods as the service already knows them,
 * handed to ClassInfo separately from {@link ClassMetadata} so that the
 * header alone can answer hierarchy queries.
 *
 * <p>ClassInfo builds member objects from this on demand, so it must not
 * change once handed over. Method bodies are left out, and ClassInfo reads
 * them from bytecode only when asked.</p>
 */
public final class ClassMembers {

    /**
     * Fields or methods in declaration order, one entry per index
     */
    public static final class Table {

        public static final Table EMPTY = new Table(new int[0], new String[0], new String[0]);

        private final int[] access;

        private final String[] names;

        private final String[] descs;

        /**
         * @param access access flags per member
         * @param names member names
         * @param descs member descriptors
         */
        public Table(int[] access, String[] names, String[] descs) {
            this.access = access;
            this.names = names;
            this.descs = descs;
        }

        /**
         * @return number of members in this table
         */
        public int size() {
            return this.names.length;
        }

        /**
         * @param index member index
         * @return the member's access flags
         */
        public int getAccess(int index) {
            return this.access[index];
        }

        /**
         * @param index member index
         * @return the member's name
         */
        public String getName(int index) {
            return this.names[index];
        }

        /**
         * @param index member index
         * @return the member's descriptor
         */
        public String getDesc(int index) {
            return this.descs[index];
        }

    }

    public static final ClassMembers EMPTY = new ClassMembers(Table.EMPTY, Table.EMPTY);

    private final Table fields;

    private final Table methods;

    /**
     * @param fields declared fields
     * @param methods declared methods, including initialisers
     */
    public ClassMembers(Table fields, Table methods) {
        this.fields = fields;
        this.methods = methods;
    }

    /**
     * @return the declared fields
     */
    public Table getFields() {
        return this.fields;
    }

    /**
     * @return the declared methods, including initialisers
     */
    public Table getMethods() {
        return this.methods;
    }

}
