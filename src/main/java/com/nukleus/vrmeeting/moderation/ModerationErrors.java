package com.nukleus.vrmeeting.moderation;

import com.nukleus.vrmeeting.accountdeletion.AccountDeletionException;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = {ParticipantModerationController.class, AdminReportController.class,
        PhotonClientController.class, PhotonCallbackController.class})
public class ModerationErrors {
    @ExceptionHandler(AccountDeletionException.class)
    ResponseEntity<?> denied(AccountDeletionException e) { return error(e.getStatus(), e.getCode()); }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class,
                       MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> invalid(Exception e) { return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"); }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<?> unavailable(DataAccessException e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "MODERATION_UNAVAILABLE");
    }

    private ResponseEntity<?> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code, "message", code));
    }
}
