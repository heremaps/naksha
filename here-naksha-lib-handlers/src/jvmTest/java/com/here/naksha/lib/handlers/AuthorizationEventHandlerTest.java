package com.here.naksha.lib.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.here.naksha.lib.core.IEvent;
import com.here.naksha.lib.core.INaksha;
import naksha.auth.ServiceUserRights;
import naksha.auth.UserAction;
import naksha.auth.UserRightsMatrix;
import naksha.base.IUserRightsMatrix;
import naksha.base.NakshaError;
import naksha.model.NakshaContext;
import naksha.model.request.ErrorResponse;
import naksha.model.request.Response;
import naksha.model.request.SuccessResponse;
import naksha.model.request.WriteRequest;
import org.junit.jupiter.api.Test;

class AuthorizationEventHandlerTest {

  @Test
  void unknownRightsMatrixDoesNotAuthorizeWrites() {
    IEvent event = writeEvent();
    ErrorResponse response = assertInstanceOf(ErrorResponse.class, process(event, new IUserRightsMatrix() {}));
    assertEquals(NakshaError.FORBIDDEN, response.getError().getCode());
    verify(event, never()).sendUpstream();
  }

  @Test
  void concreteRightsMatrixCanStillAuthorizeWrites() {
    IEvent event = writeEvent();
    SuccessResponse response = new SuccessResponse();
    when(event.sendUpstream()).thenReturn(response);
    UserRightsMatrix matrix = new UserRightsMatrix().withService(AuthorizationEventHandler.SERVICE_NAKSHA,
        new ServiceUserRights().withAction("writeFeatures", new UserAction()));

    assertSame(response, process(event, matrix));
    verify(event).sendUpstream();
  }

  private static IEvent writeEvent() {
    IEvent event = mock(IEvent.class);
    when(event.getRequest()).thenReturn(new WriteRequest());
    return event;
  }

  private static Response process(IEvent event, IUserRightsMatrix matrix) {
    NakshaContext previous = NakshaContext.currentContext();
    NakshaContext.newInstance("auth-test").withUrm(matrix).attachToCurrentThread();
    try {
      return new AuthorizationEventHandler(mock(INaksha.class)).process(event);
    } finally {
      previous.attachToCurrentThread();
    }
  }
}
