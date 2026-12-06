package ec.uio.geography.application;

import ec.uio.geography.domain.Geography.Access;
import ec.uio.geography.domain.Geography.Scope;

public interface StudyAuthorizer {
    Scope resolve(Access access, boolean write);
}
