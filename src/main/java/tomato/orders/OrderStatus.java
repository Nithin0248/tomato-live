package tomato.orders;

import java.util.Set;
import tomato.auth.Role;

/** The only place that says which transitions are legal and who may make them. */
public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    public boolean canMoveTo(OrderStatus next) {
        return switch (this) {
            case PLACED -> next == ACCEPTED || next == CANCELLED;
            case ACCEPTED -> next == READY || next == CANCELLED;
            case READY -> next == PICKED_UP || next == CANCELLED;
            case PICKED_UP -> next == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    /** Ownership is checked separately; this is only the role rule for moving from this status. */
    public boolean allowedFor(Role role, OrderStatus next) {
        if (role == Role.ADMIN) return true;
        return switch (next) {
            case ACCEPTED, READY -> role == Role.RESTAURANT;
            case PICKED_UP, DELIVERED -> role == Role.RIDER;
            case CANCELLED -> (role == Role.CUSTOMER && this == PLACED)
                    || (role == Role.RESTAURANT && Set.of(PLACED, ACCEPTED, READY).contains(this));
            case PLACED -> false;
        };
    }
}
