package com.meld.extension.channelisolation;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import kotlin.Result;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.coroutines.intrinsics.CoroutineSingletons;
import kotlin.coroutines.jvm.internal.ContinuationImpl;

/**
 * Pure-Java bridge for invoking R8-narrowed Kotlin suspend methods (whose compiled continuation
 * parameter is {@link ContinuationImpl}) from extension Java code without pulling extra Kotlin
 * stdlib helpers into {@code extension.mpe}.
 */
final class SuspendBridge {
    interface Callback {
        void onComplete(Object value, Throwable error);
    }

    private SuspendBridge() {
    }

    static void invoke(
            Method method,
            Object receiver,
            Object[] argsBeforeContinuation,
            Callback callback
    ) {
        final CallbackContinuation continuation = new CallbackContinuation(callback);
        Object[] fullArgs = new Object[argsBeforeContinuation.length + 1];
        System.arraycopy(argsBeforeContinuation, 0, fullArgs, 0, argsBeforeContinuation.length);
        fullArgs[argsBeforeContinuation.length] = continuation;
        try {
            Object result = method.invoke(receiver, fullArgs);
            if (result != CoroutineSingletons.COROUTINE_SUSPENDED) {
                continuation.deliver(result, null);
            }
        } catch (InvocationTargetException e) {
            Throwable cause = (e.getCause() != null) ? e.getCause() : e;
            continuation.deliver(null, cause);
        } catch (Throwable t) {
            continuation.deliver(null, t);
        }
    }

    private static final class NoopCompletion implements Continuation<Object> {
        static final NoopCompletion INSTANCE = new NoopCompletion();

        @Override
        public CoroutineContext getContext() {
            return EmptyCoroutineContext.INSTANCE;
        }

        @Override
        public void resumeWith(Object result) {
            // Terminal completion; result already delivered in CallbackContinuation.invokeSuspend.
        }
    }

    private static final class CallbackContinuation extends ContinuationImpl {
        private final Callback callback;
        private volatile boolean completed;

        CallbackContinuation(Callback callback) {
            super(NoopCompletion.INSTANCE);
            this.callback = callback;
        }

        @Override
        public CoroutineContext getContext() {
            return EmptyCoroutineContext.INSTANCE;
        }

        @Override
        public Object invokeSuspend(Object result) {
            if (result instanceof Result.Failure) {
                deliver(null, ((Result.Failure) result).exception);
            } else {
                deliver(result, null);
            }
            return null;
        }

        void deliver(Object value, Throwable error) {
            if (completed) {
                return;
            }
            synchronized (this) {
                if (completed) {
                    return;
                }
                completed = true;
            }
            if (callback != null) {
                callback.onComplete(value, error);
            }
        }
    }
}
