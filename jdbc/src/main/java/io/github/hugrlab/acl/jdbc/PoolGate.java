package io.github.hugrlab.acl.jdbc;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * What a lease's objects pass on their way to the session: a statement or a metadata object kept after the lease's close
 * makes no call - the session may be another user's by then - and a close while a call still runs gives the session up
 * only when that call has ended.
 */
final class PoolGate {
	private final Runnable last; // what the call that ran at the close does once it has ended
	private int running;
	private boolean ended;
	private volatile boolean changed;

	PoolGate(Runnable last) {
		this.last = last;
	}

	/** Closes the gate; whether nothing runs - otherwise the last call out does the rest. */
	synchronized boolean end() {
		ended = true;
		return running == 0;
	}

	/** Whether a text that ran may have left the session in another state than it was: a transaction, a SET, a temp. */
	boolean changed() {
		return changed;
	}

	private synchronized boolean enter() {
		if (ended) {
			return false;
		}
		running++;
		return true;
	}

	private void exit() {
		boolean done;
		synchronized (this) {
			done = --running == 0 && ended;
		}
		if (done) {
			last.run();
		}
	}

	<T> T run(AclConnection.Call<T> call) throws SQLException {
		if (!enter()) {
			throw closed();
		}
		try {
			return call.run();
		} finally {
			exit();
		}
	}

	private static SQLException closed() {
		return new PoolException(PoolError.CLOSED, PoolError.LEASE_CLOSED, null);
	}

	/** Arrow's object behind the gate, and every statement and metadata object it makes. */
	<T> T guard(Class<T> type, Object target) {
		return type.cast(Proxy.newProxyInstance(PoolGate.class.getClassLoader(), new Class<?>[] {type}, new Guard(target)));
	}

	private final class Guard implements InvocationHandler {
		private final Object target;

		Guard(Object target) {
			this.target = target;
		}

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			switch (method.getName()) {
			case "unwrap": // what is under it knows no gate
				if (((Class<?>) args[0]).isInstance(proxy)) {
					return proxy;
				}
				throw new SQLException("duckdb-acl: a pooled connection's object is no " + args[0]);
			case "isWrapperFor":
				return ((Class<?>) args[0]).isInstance(proxy);
			case "equals":
				return args[0] == proxy;
			case "isClosed", "hashCode", "toString":
				return call(method, args);
			default:
			}
			if (!enter()) {
				if (method.getName().equals("close") || method.getName().equals("cancel")) {
					return null; // the lease's close did it
				}
				throw closed();
			}
			if (args != null && args[0] instanceof String text && isRun(method.getName())
			    && AclSql.mayChangeSession(text)) {
				changed = true;
			}
			try {
				if (target instanceof Statement statement && args != null && args[0] instanceof String
				    && method.getName().startsWith("execute")) {
					ArrowSession.closeLast(statement);
				}
				Object result = call(method, args);
				Class<?> type = method.getReturnType();
				return result != null && (Statement.class.isAssignableFrom(type) || type == DatabaseMetaData.class)
				    ? guard(type, result)
				    : result;
			} finally {
				exit();
			}
		}

		private static boolean isRun(String name) {
			return name.startsWith("execute") || name.startsWith("prepare") || name.equals("addBatch");
		}

		private Object call(Method method, Object[] args) throws Throwable {
			try {
				return method.invoke(target, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			}
		}
	}
}
