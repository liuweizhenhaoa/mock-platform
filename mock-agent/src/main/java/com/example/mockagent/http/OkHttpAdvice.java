package com.example.mockagent.http;

import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

/**
 * ByteBuddy advice for {@code OkHttpClient.newCall(Request)}.
 *
 * <p>{@code newCall} is final and OkHttp contains synthetic members that cannot be rebased, so
 * MethodDelegation cannot be used here. Advice changes only the method body and replaces the
 * returned {@code Call} with the recording proxy; a miss returns the original call untouched.</p>
 */
public final class OkHttpAdvice {

    private OkHttpAdvice() {
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Argument(0) Object request,
                            @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC)
                            Object call) {
        call = OkHttpInterceptor.wrapCall(call, request);
    }
}
