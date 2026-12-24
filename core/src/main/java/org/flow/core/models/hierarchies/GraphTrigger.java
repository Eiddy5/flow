package org.flow.core.models.hierarchies;

import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.runtime.model.TriggerRecord;

public class GraphTrigger extends AbstractGraphTrigger {
    public GraphTrigger(AbstractTrigger triggerDeclaration, TriggerRecord trigger) {
        super(triggerDeclaration, trigger);
    }
}
