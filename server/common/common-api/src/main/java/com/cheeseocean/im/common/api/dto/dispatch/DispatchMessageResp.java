package com.cheeseocean.im.common.api.dto.dispatch;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 在线投递调度响应结果。
 *
 * @author xxxcrel
 */
@Data
public class DispatchMessageResp implements Serializable {

    private static final long serialVersionUID = 1L;

    private List<DispatchResult> results = new ArrayList<>();

    public void setResults(List<DispatchResult> results) {
        this.results = results == null ? new ArrayList<>() : new ArrayList<>(results);
    }
}
