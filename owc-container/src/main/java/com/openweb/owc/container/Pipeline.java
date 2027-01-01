package com.openweb.owc.container;

import com.openweb.owc.servlet.RequestImpl;
import com.openweb.owc.servlet.ResponseImpl;

/**
 * 容器级责任链（Engine/Host/Context/Wrapper 各一条）。
 */
public interface Pipeline {

    Valve basic();

    void setBasic(Valve valve);

    void addValve(Valve valve);

    void removeValve(Valve valve);

    Valve[] valves();

    void invoke(RequestImpl request, ResponseImpl response) throws Exception;
}
