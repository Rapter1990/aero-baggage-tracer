package com.aerotrace.gateway.error;

import com.aerotrace.common.logging.LogMasker;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/**
 * A failure once part of an answer has been sent, typically a service that breaks off while its
 * answer is being copied. The status can no longer change and anything written would be appended to
 * the part, so the only honest thing left is to have the container close the connection without
 * ending the response properly: the client then cannot take the part for the whole answer.
 *
 * <p>It comes before every other resolver, the exception handlers included, because it must not be
 * left to them. They would write an error body after the part. And Spring takes an exception that
 * looks like the client going away, an {@link java.io.EOFException} anywhere in its causes for
 * example, as handled, and ends the response as if it were complete; compressed content that a
 * service cuts short fails exactly like that. Throwing from an exception handler does not help,
 * because Spring then carries on with the original exception. Throwing from here does.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class UnfinishedAnswerResolver implements HandlerExceptionResolver, Ordered {

  private static final Logger LOG = LoggerFactory.getLogger(UnfinishedAnswerResolver.class);

  /** Carries a fixed text and no cause, so that nothing about it can be mistaken. */
  static final class AnswerLeftUnfinishedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    AnswerLeftUnfinishedException() {
      super("The answer was left unfinished");
    }
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }

  @Override
  public ModelAndView resolveException(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
    if (!response.isCommitted()) {
      return null; // Nothing is on its way yet: the exception handlers can still answer.
    }
    if (clientLeft(ex)) {
      LOG.debug("The client went away while an answer was being sent", ex);
      return new ModelAndView();
    }
    // Masked, as in the shared handler: a message can embed request data.
    LOG.warn(
        "An answer could not be completed after it had started; closing the connection: {}: {}",
        ex.getClass().getName(),
        LogMasker.mask(ex.getMessage()));
    LOG.debug("Unfinished answer trace", ex);
    throw new AnswerLeftUnfinishedException();
  }

  /**
   * The container raises this one when its own connection fails, to the client: never downstream.
   */
  private static boolean clientLeft(Throwable ex) {
    for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
      if (cause instanceof ClientAbortException) {
        return true;
      }
    }
    return false;
  }
}
