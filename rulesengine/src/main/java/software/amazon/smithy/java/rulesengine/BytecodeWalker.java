/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.nio.ByteBuffer;

/**
 * Utility for walking through bytecode instructions, understanding instruction boundaries
 * and operand sizes. This prevents misinterpreting operands as opcodes. Instruction layouts come from
 * {@link Opcodes#operandWidths}.
 */
final class BytecodeWalker {
    private final ByteBuffer code;
    private int pc;

    public BytecodeWalker(byte[] code) {
        this(ByteBuffer.wrap(code));
    }

    public BytecodeWalker(byte[] code, int startOffset) {
        this(ByteBuffer.wrap(code), startOffset);
    }

    public BytecodeWalker(ByteBuffer code) {
        this(code, 0);
    }

    public BytecodeWalker(ByteBuffer code, int startOffset) {
        this.code = code.duplicate();
        this.pc = startOffset;
    }

    public boolean hasNext() {
        return pc < code.limit();
    }

    public int getPosition() {
        return pc;
    }

    public byte currentOpcode() {
        if (!hasNext()) {
            throw new IllegalStateException("No more instructions");
        }
        return code.get(pc);
    }

    public boolean advance() {
        if (!hasNext()) {
            return false;
        }
        int length = getInstructionLength();
        if (length < 0) {
            return false; // Unknown opcode
        }
        int next = pc + length;
        if (next > code.limit()) {
            return false; // Instruction extends past end
        }
        pc = next;
        return true;
    }

    public int getInstructionLength() {
        if (!hasNext()) {
            return -1;
        }
        int length = getInstructionLength(code.get(pc));
        // Validate the full instruction fits within the buffer
        if (length > 0 && pc + length > code.limit()) {
            return -1;
        }
        return length;
    }

    public int getOperandCount() {
        // If the instruction doesn't fully fit in the buffer, report 0 operands
        if (getInstructionLength() < 0) {
            return 0;
        }
        return Opcodes.operandWidths(currentOpcode()).length;
    }

    public int getOperand(int index) {
        byte opcode = currentOpcode();
        byte[] widths = Opcodes.operandWidths(opcode);
        if (widths == null || index < 0 || index >= widths.length) {
            throw new IllegalArgumentException("Invalid operand index " + index + " for opcode " + opcode);
        }
        int offset = pc + 1;
        for (int i = 0; i < index; i++) {
            offset += widths[i];
        }
        return widths[index] == 1
                ? code.get(offset) & 0xFF
                : ((code.get(offset) & 0xFF) << 8) | (code.get(offset + 1) & 0xFF);
    }

    public int getJumpTarget() {
        byte opcode = currentOpcode();
        if (opcode == Opcodes.JNN_OR_POP || opcode == Opcodes.JMP_IF_FALSE || opcode == Opcodes.JUMP) {
            int offset = getOperand(0);
            return pc + getInstructionLength(opcode) + offset;
        }
        throw new IllegalStateException("Not a jump instruction: " + opcode);
    }

    public boolean isReturnOpcode() {
        byte op = currentOpcode();
        return op == Opcodes.RETURN_VALUE || op == Opcodes.RETURN_ENDPOINT
                || op == Opcodes.RETURN_ERROR
                || op == Opcodes.SET_REG_RETURN;
    }

    public static int getInstructionLength(byte opcode) {
        return Opcodes.instructionLength(opcode);
    }
}
